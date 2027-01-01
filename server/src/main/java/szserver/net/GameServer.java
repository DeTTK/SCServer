package szserver.net;

import szserver.util.GameResources;

import szserver.client.*;
import environment.protocol.EnvironmentWire;
import scvehicles.protocol.VehicleWire;
import scvehicles.protocol.VehicleAction;
import scvehicles.protocol.VehicleActionProfiles;
import scvehicles.protocol.VehicleSeats;
import scvehicles.protocol.VehicleTypes;
import szserver.commands.CommandService;
import szserver.commands.WorldEditChat;
import szserver.util.*;
import szserver.inventory.*;
import szserver.persistence.CharacterLocations;
import szserver.world.World;
import szserver.world.WorldLoop;
import java.io.*;
import java.net.*;
import java.nio.*;
import java.nio.file.*;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.*;
import com.google.gson.JsonObject;

/** Loopback multiplayer arena. One owner for transport/session/combat state.
 * Fixed tick deadlines; bounded reliable windows; native serializers warmed before listening.
 * Durable account/ticket IO runs on bounded login and storage workers.
 */
public final class GameServer implements AutoCloseable,CreativeGiveHooks.Host {
    private static final int MAX_SESSIONS=32,WINDOW=128,MAX_QUEUE=2048;
    // The relay carries up to 1000 bytes of game UDP in one datagram.
    // The launcher's Iroh relay splits UDP payloads above 1000 bytes.
    private static final int UDP_BYTES=1000,FRAGMENT=UDP_BYTES-25;
    private static final int CHUNK_REFILL=128;
    private static final int CHUNK_QUEUE=(256*1100+FRAGMENT-1)/FRAGMENT;
    private record LauncherReload(long deadline,long life,int hand,UUID firearm,UUID launcher,int ammo,ItemStack expected) {}
    private record ShotKey(long seed,int sequence){}
    private record StreamHit(UUID firearm,int target,long targetLife,PlayerClones.Clone<Session> copy,BotKey bot,int count,long at){}
    private final EjectionCycle ejection;private EmissionSchedule emissions;private long emissionAlertAt;private String emissionWeatherError="";
    private final byte[] cardDesigns;
    private byte[] ejectionFrame;
    private boolean winter;
    private Snowstorm storm;private szserver.world.SkyLight skyLight;private byte[] stormFrame;
    private record Swing(int kind,int combo,ItemStack weapon,long ready,long expires,MeleeProfile profile){}
    private record BotKey(String id,long incarnation){}
    private record Recipient(InetSocketAddress address,UUID incarnation){}
    private final NativeEntityIds entityIds=new NativeEntityIds();
    private final szserver.world.WorldItems worldItems;private final String itemWorld;private long itemCollected,itemDropped,itemFailures,itemRequests,boltThrows,boltTriggers;private String lastItemFailure="";private final Set<UUID> remoteItemExpiry=new HashSet<>(),boltTriggered=new HashSet<>();
    private final CorpseLifecycle<Recipient> corpses=new CorpseLifecycle<>(entityIds);
    private record CorpseDonor(int entity,boolean release){}
    // Native ragdolls copy the donor skeleton asynchronously; retire both together.
    private final Map<Integer,CorpseDonor> corpseDonors=new HashMap<>();
    private final Set<Integer> retainedDonors=new HashSet<>();
    private boolean retainedDonor(int entity){return retainedDonors.contains(entity);}
    private final PlayerClones<Session> clones=new PlayerClones<>(entityIds);
    private long poseRevision,completionRequests,cloneHits,cloneKills;
    private long respawnCooldowns,respawnRetries;
    private static BotKey botKey(World.View view){return new BotKey(view.id(),view.incarnation());}
    private record Sent(byte[] payload,long first,long last,int attempts){}
    private static final class Teleport {World.Vec target;boolean surface,respawnRequested;int phase;long deadline,nextRetry;CompletableFuture<Integer> height;CompletableFuture<Void> save;TerrainProjection.Prepared center;String reply;Teleport(World.Vec target,boolean surface,String reply,long now){this.target=target;this.surface=surface;this.reply=reply;deadline=now+8_000_000_000L;}}
    private record ParseTarget(Session session,int lane){}
    public GameInventory creativeInventory(){return inventories;}
    public Collection<Session> creativeSessions(){return List.copyOf(sessions.values());}
    public boolean creativeDeveloper(Session session){return session.ready&&administrator(session);}
    public UUID creativeCharacter(Session session){return character(session);}
    public void creativeSend(Session session,byte[] packet){enqueueOrRetire(session,packet);}
    public void creativeDeny(Session session,String error){denyNativeGrant(session,error);}
    private static final class Lane {boolean parsing;int rx,tx;long lastAck;final ReliableAcks acks=new ReliableAcks();final Map<Integer,byte[]> received=new HashMap<>();final LinkedHashMap<Integer,Sent> sent=new LinkedHashMap<>();final ReliableOutput queued=new ReliableOutput(FRAGMENT,MAX_QUEUE);final ReliableInput stream=new ReliableInput();}
    private record ScaleChange(Session requester,double[] position,playerscale.ScaleValue scale,CompletableFuture<Integer> query,long deadline){}
    private long scaleRevision;private String lastScaleError="";
    private static final class MedicineUse {
        final GameItems.Medicine medicine;final Inventory.Address address;final ItemStack original;final long started,death;final int hand;final boolean initiallyFull;boolean charged;int effect;
        MedicineUse(Session s,GameItems.Medicine medicine,Inventory.Address address,ItemStack original,long now){this.medicine=medicine;this.address=address;this.original=original;started=now;death=s.deathGeneration;hand=s.handContainer;initiallyFull=s.hp>=s.maxHp-.001f;}
    }
    private record QuickIntent(szserver.client.ClientStateAdapter.QuickBindRequest binding,Integer use,ItemStack source){}
    static final class Session {
        final MapExportLease exportView = new MapExportLease();
        /** Rust client session: frames are translated by RustDialect. */
        boolean rust;RustDialect dialect;final RustDialect.Peer rustPeer=new RustDialect.Peer();final Set<Long> voids=new HashSet<>(); // chunks without map data, sent as air
        /** Time of the last cry of pain. */
        long cried;
        final Map<Long,Long> chunkShownAt=new HashMap<>(); // when a chunk was first sent, see actorChunkReady
        /** With /catalog on, opening a handbook entry gives the item. */
        /** Protected after leaving a base until then (ms, 0 = no); seconds last shown. */
        long greenUntil;int greenShown;long quietTold;
        /** Wide range scanner picked last in the tool wheel; out = shown to the client as the chosen device. */
        HandPackets.HeldOverride scanner,lastTool;boolean scannerOut;
        /** Just reached a safe zone with things found outside. */
        boolean secureLoot;
        boolean inBase,catalogGive,catalogHinted,menu,menuHinted,shiftDown,altDown;final TreeSet<Integer> held=new TreeSet<>();boolean noclip;float flySpeed=1,walkSpeed=1;int flagFilter=1,locationFilter=1;Set<String> shownFlags=Set.of();long catalogNext;
        /** Weather last sent to a Rust client (null = none yet), its winter flag, next storm renewal. */
        String rustWeather;boolean rustWinter;long rustWeatherAgain;
        StreamHit streamHit;
        CompletableFuture<byte[]> voiceReply;
        CompletableFuture<String> speakReply;RustVoice.Join voiceRequest;String voiceRoom;boolean disconnecting,nearVoice,nightVision,aimReported;int nearVoiceSent;final Set<Integer> nearVoiceSeen=new HashSet<>();
        long nextVoiceRequest;
        szserver.voice.VoicePackets.Request lastVoiceRequest;
        float characterScale=1,configuredScale=1;boolean scaleCapable,scaleSaving,scaleRestore;long scaleHelloAt;ScaleChange scaleChange;
        final PlayerAnimation animation=new PlayerAnimation();final PlayerReplication replication=new PlayerReplication();final PlayerReplication botReplication=new PlayerReplication();final PlayerReplication cloneReplication=new PlayerReplication();final PlayerMotion motion=new PlayerMotion();String forcedAnimation;long lastCompletion;final Map<Integer,String> poses=new HashMap<>();
        boolean vehicleCapable,vehicleArticulation,vehicleFleet,vehicleContacts,vehicleInteractions;long vehicleCommandAt;
        boolean fpvCapable;long fpvOwnerSent;final Map<UUID,Long> fpvWorldSent=new HashMap<>();final Set<UUID> fpvUsed=new HashSet<>();
        final InetSocketAddress address;final UUID incarnation=UUID.randomUUID();final int id,clientId;final byte[] cookie;final long challengeStarted=System.nanoTime();final ReliableRetryTiming retryTiming=new ReliableRetryTiming();final Lane[] lanes={new Lane(),new Lane()};final ChunkSendWindow chunkSend=new ChunkSendWindow();
        String botSide="";boolean north;long northAt,scanDrain;SicknessState sickness=SicknessState.EMPTY;Map<String,SicknessRules.State> sicknessSent=Map.of();Map<String,Float> sicknessExposure=Map.of(),sicknessExposureSent=Map.of();Map<String,Hazards.Dose> hazard=Map.of(),hazardSent=Map.of();List<szserver.world.HazardZone> hazardZones=List.of();double[] hazardAsked,hazardCentre;long hazardAt;CompletableFuture<List<szserver.world.HazardZone>> hazardQuery;long sicknessSendAt;CharacterEffects effects=new CharacterEffects();MedicineUse medicineUse;GrenadePulseEffects pulses=new GrenadePulseEffects();final AreaEffects areaEffects=new AreaEffects();List<AreaExposure.Contact> selectedAreas=List.of();Map<String,Float> stats=Map.of();long lastDamage,lastVitals,damageWall,deadUntil,effectsExpireBefore;boolean vitalsDue;Knockdown knock=new Knockdown(Knockdown.Rules.DEFAULT);boolean injecting;double[] velocity=new double[3];CharacterLocations.PlayerState restoredState,lastStateRequest;CharacterLocations.StateSave stateSave,respawnStateSave;CompletableFuture<Void> joinVitals;boolean vitalsQueued;
        byte[] movementConfiguration,lastMovementConfigurationSent;float stamina=1,maxStamina=1,observedStamina=1;long lastInput,lastStaminaCorrection;Float reportedStamina;
        final ArrayDeque<ItemCare.Target> binding=new ArrayDeque<>();boolean wornChanged=true;ServiceWindow service;
        final Map<Object,ItemCare.Wear> wear=new HashMap<>();long wearAt,wearWritten;ArmourPlates.Plate plate;ItemStack plateSuit;/** Seconds the container was worn since the last write. */ double worn;/** The plate protects from then on (nanoTime, 0 = at once). */ long plateReady;
        long warmAt;boolean warm;Traders.Window vendor;final VendorCart sellCart=new VendorCart(false),barterCart=new VendorCart(true);int dialogId;int dialogEntity;String dialogBot;Traders.Barter barter;int barterVariant;boolean barterBusy;int trackedQuest=-1;String dialogMenu="",dialogTrader="";long dialogReplacedAt,thankedAt;Dialogues.Conversation dialogTalk;String dialogTalkPage="";Dialogues.Person dialogPerson;BaseSounds.Speaker dialogSpeaker;int dialogRecording;String dialogNpc="",dialogQuest="";final Set<String> heard=new HashSet<>();Map<String,World.Vec> contractSpots=Map.of();
        /** The last monster whose bite made this player bleed. */ String bittenBy;final Reactions reactions=new Reactions();final Set<BotKey> bots=new HashSet<>(),mobCloaked=new HashSet<>();final Map<BotKey,IdleClips.Playing> idle=new HashMap<>();boolean mobConfigsSent;final Map<BotKey,Integer> mobState=new HashMap<>(),mobSwing=new HashMap<>();final Map<BotKey,Long> mobBusy=new HashMap<>();final Map<BotKey,MobRest> mobRest=new HashMap<>();final Map<BotKey,Float> botHealth=new HashMap<>(),botMaximum=new HashMap<>();final Map<BotKey,szserver.world.ActorPresentation> botAppearances=new HashMap<>();
        TerrainProjection.Prepared completeTiles;int completeTileAt;
        final ChunkFaults faults=new ChunkFaults();final ChunkDeliveryBook deliveries=new ChunkDeliveryBook();final Map<Long,UUID> cachedRequests=new HashMap<>();long manifestRetryAt;
        final ChunkWindow window;CompletableFuture<List<ChunkManifests.Row>> manifest;List<Long> manifestKeys=List.of();long windowEpoch,manifestEpoch;
        final ArrayDeque<QuickIntent> quickIntents=new ArrayDeque<>();boolean quickPending;
        final WorldEditChat editor=new WorldEditChat();
        GameInventory.Weapon baseWeapon;
        CompletableFuture<String> statTuningEdit;
        boolean barricadePending;
        StatTuningPackets.Request statTuningRequest;
        PlayerRules.Mode gameplayMode=PlayerRules.Mode.STALKER;boolean blockEditing;String faction="stalker";
        boolean pointFunnelImpacts, boltImpactEffects, weaponActionEvents;
        byte[] cardAttribute;
        boolean overloadDisabled;
        Overload overload=Overload.NONE;
        long nextWeigh;
        Future<GameItems.Load> weighing;
        Inventory measured;
        float measuredBonus;
        boolean nearbyCapable,rosterFactions,ownFriends;
        ItemStack scanningItem,checkedDetector;
        Future<GameItems.Detector> detectorRead;
        long detectorChargeAt,nextDetectorView;
        float detectorRange;
        boolean detectorPending;
        List<DetectorPoint> detectorPoints=List.of();
        long joinedNanos,nextNativeSquadPositions;int skyShown;long skyNext;
        PlayerSquads.Roster nativeSquad;
        List<NativeSocialPackets.Position> nativeSquadPositions=List.of();
        List<PlayerSquads.Waypoint> nativeWaypoints=List.of();
        int nearbyRadius=60,radarPlayers;
        long nextRadarRefresh;
        boolean mapSquadOnly;
        long nextPlayerMarkers;
        List<BaseScreens.PlayerMarker> playerMarkers=List.of();
        PlayerMapSnapshot mapSnapshot;
        long nextNearby;
        int visualHand=-1;long visualHandUntil;
        final GrenadeUse grenadeUse=new GrenadeUse();int grenadePrediction=-1;long nextVrBolt;
        DeathSource.Report deathReport=DeathSource.Report.UNKNOWN;UUID grenadeDeath;long reviveCheckAt;CorpseLifecycle.Corpse<Recipient> lastCorpse;Swing swing;boolean sceneSwingResolved;long nextAttack,life,deathGeneration,drawUntil;Integer lastShotClientTick;
        CompletableFuture<LocalAccounts.Grant> authentication;UUID loginProtocol;CompletableFuture<Integer> placement;CompletableFuture<Void> spawnSave;CompletableFuture<Integer> spawnCheck;long spawnDeadline,nextSpawnCheck;World.Vec requestedSpawn;UUID spawnScope;double[][] candidates;int candidate;long placementDeadline,nextPlacement;boolean positioned,inventoryReady,respawning;long last=System.nanoTime();boolean accepted,ready;final InventoryScreen inventoryScreen=new InventoryScreen();int handContainer=HandPackets.PRIMARY;HandPackets.HeldOverride handOverride;GameInventory.Weapon weapon;LocalAccounts.Grant grant;int entity,clientTick,sequence,rounds,reserve,reloadCount;long lastShot,reloadAt;Unjamming unjamming;boolean unjammingPending;float hp=100,maxHp=100,yaw,pitch;double[] pos;final PlayerPosture posture=new PlayerPosture();int mode;double speed;boolean ground=true,holstered;UUID firearm;final ChunkSubscriptions chunks=new ChunkSubscriptions();final Map<Long,Long> chunkRevisions=new HashMap<>();TerrainProjection.Prepared deltas;long deltaChunk;int deltaAt;final Set<Long> pendingChunks=new LinkedHashSet<>();int chunkX=Integer.MIN_VALUE,chunkZ=Integer.MIN_VALUE;final Map<ShotKey,Long> seenShots=new LinkedHashMap<>();
        long nextLocalSocketCheck;
        boolean localSocketAlive;
        boolean localReceiverStillBound(long now){
            if(!ready||!address.getAddress().equals(InetAddress.getLoopbackAddress())&&
                    !"127.0.0.1".equals(address.getAddress().getHostAddress()))return false;
            if(now-nextLocalSocketCheck>=0||nextLocalSocketCheck==0){
                nextLocalSocketCheck=now+5_000_000_000L;
                localSocketAlive=ReliableRetryTiming.receiverBound(address);
            }
            return localSocketAlive;
        }
        Session(InetSocketAddress address,int id,int clientId,byte[] cookie,ChunkStreamingSettings settings){this.address=address;this.id=id;this.clientId=clientId;this.cookie=cookie;window=new ChunkWindow(settings.distance(),settings.outstandingLimit());}
        long authenticationOrder;CompletableFuture<Boolean> accountPreparation;CompletableFuture<Void> inventoryPreparation;boolean inventoryPinned;CharacterLocations.Lease locationLease;UUID locationProtocol;Teleport teleport;final TeleportGuard teleportGuard=new TeleportGuard();CompletableFuture<Void> warpSave;String warpReply;CompletableFuture<World.Vec> warpRead;String warpReadName;long warpReadLife;
        final PortalLookup portalLookup=new PortalLookup();final FallRescue fall=new FallRescue();final WorldBorder.State border=new WorldBorder.State();long portalUntil;UUID portalUse;long portalUseUntil;final Map<UUID,DoorQuestion> doorQuestions=new LinkedHashMap<>();final Map<UUID,PortalStatus> portalStatuses=new LinkedHashMap<>();CompletableFuture<JsonObject> sceneInteraction;long sceneInteractionAt;
        CompletableFuture<szserver.persistence.WorldEnvironment.State> environmentSave;boolean weatherCommand;final EnvironmentAccess.Client environmentClient=new EnvironmentAccess.Client();CompletableFuture<String> allianceChange;boolean factionChanging,choosingFaction;
        final ArrayDeque<CompletableFuture<NativeBlockAccess.Outcome>> blockSaves=new ArrayDeque<>();final LinkedHashMap<Long,BlockRepair> blockRepairs=new LinkedHashMap<>();
        UUID anomalyStasis;long anomalyMirrorUntil;float anomalySlow=1;final Set<UUID> anomalyCircuses=new HashSet<>();
        final Map<Integer,SceneRead> sceneReads=new LinkedHashMap<>();
        final Map<Integer,SceneConfigurationPackets.Request> waitingSceneReads=new LinkedHashMap<>();final UUID sceneWriter=UUID.randomUUID();final ArrayDeque<SceneSave> sceneSaves=new ArrayDeque<>();
        long nextSceneErrorLog;
        PhysicalReload.Cycle physicalCycle;boolean physicalPending;PhysicalReload.Request physicalLast;UUID physicalIdentity;byte[] physicalReply;
        final WeaponActions weaponActions=new WeaponActions();LauncherReload launcherReload;
        Inventory.Address adminSelected;int creativeSelected;final Map<Integer,Integer> creativeHints=new HashMap<>();
        final ArrayDeque<NativeGrant> nativeGrants=new ArrayDeque<>();int nativeGrantBytes;boolean nativeGrantPending;
        final Map<UUID,ItemMotion> worldItemsSeen=new HashMap<>();int dropSequence=-1;long lastItemDrop,lastItemPickup;
        int lootboxItem=-1,lootSequence;OpenedCase openedCase;final LinkedHashMap<Integer,LootReply> lootReplies=new LinkedHashMap<>();
    }
    private static final class BlockRepair {final Set<World.Block> points=new LinkedHashSet<>();CompletableFuture<NativeBlockAccess.Repair> future;}
    private long physicalAccepted,physicalDenied,physicalDuplicates;
    private long replicationFrames,replicationRecords,replicationBytes,replicationDeferred;
    private record NativeGrant(Session target,NativeAdminPackets.Give give,Inventory.Address weapon,ItemStack expected,long life,long queuedAt,int bytes){}
    private final GiveTiming giveTiming=new GiveTiming();
    /** The case window that is open now: what lies in it and how often it was replaced. */
    private static final class OpenedCase {final UUID receipt;final int item;final List<List<LootboxOpening.Given>> boxes;int used;boolean busy;OpenedCase(UUID receipt,int item,List<List<LootboxOpening.Given>> boxes){this.receipt=receipt;this.item=item;this.boxes=new ArrayList<>(boxes);}}
    private static final class LootReply {final LootboxPackets.Open request;byte[] frame;LootReply(LootboxPackets.Open request){this.request=request;}}
    private long nativeAdminAccepted,nativeAdminDenied,nativeAdminEchoes;
    private final NativeBlockAccess nativeBlocks;private long nativeBlockDenied,nativeBlockFailed,nativeBlockIntents,nativeBlockRepairs;
    private final CommandService commands;
    private final ZombieHorde zombies;private LivingWorld living;private final HordeCombat livingCombat=new HordeCombat(id->living!=null&&living.hostile(id));
    private Economy economy;private Contracts contracts;private final Path economyConfigs;private Traders traders;
    private final ArrayDeque<String> vendorTrace=new ArrayDeque<>();private final Map<Integer,Integer> vendorTraceCounts=new HashMap<>();private long vendorOpened,vendorBought,vendorFailures,useCalls,vendorSold;private long vendorSoldRoubles;private String lastUse="";private String vendorError="";
    private record SceneRead(UUID object,CompletableFuture<byte[]> future){}
    private record SceneSave(long started,CompletableFuture<JsonObject> future){}
    private final szserver.commands.SceneAccess sceneAccess;private long sceneDenied,sceneFailed,sceneUnplaced;private double sceneMaxWriteMs;
    private final AnomalySimulation anomalies;
    private CompletableFuture<szserver.world.MapObstructionAccess.AnomalyQuery> anomalyQuery;
    private szserver.world.MapObstructionAccess.AnomalyQuery anomalyScene;
    private long anomalyClock,anomalySceneAt,anomalyErrors,anomalyVelocityEchoes;
    private final Set<UUID> worldEditors;
    private final PlayerRules playerRules;
    private final LocalAccounts accounts;
    private final CharacterLocations locations;
    private final szserver.persistence.WarpStore warps;
    private final PlayerSquads squads=new PlayerSquads();
    private final WorldLocationName locationName;
    private Session locationNameRequester;
    private CompletableFuture<String> locationNameSave;
    private final szserver.persistence.WorldEnvironment environment;private final EnvironmentAccess environmentAccess;private long environmentRevision=-1,nextEnvironmentClock;
    private long teleports,teleportErrors,staleTeleportInputs;
    private long portalQueries,portalActivations,portalErrors,portalsShut;
    private long nextLocationFlush;
    private final GameInventory inventories;
    private final FactionChoice factionChoice;private final AllianceState allianceState;private long allianceRevision;
    private final Path serverOwnerProfile=Optional.ofNullable(System.getProperty("bscp.serverOwnerProfile")).map(Path::of).orElse(null);
    private static final class VitalsTask {final UUID id;final Session session;final Runnable finished;CompletableFuture<Void> save;boolean held=true;VitalsTask(UUID id,Session session,Runnable finished){this.id=id;this.session=session;this.finished=finished;}}
    private record ReviveCheck(Session target,GrenadeAreaStore.Activation source,int profile,UUID death,long life,double[] position,CompletableFuture<Integer> placement){}
    private final Map<UUID,ReviveCheck> reviveChecks=new LinkedHashMap<>();private long revives,reviveDenied,reviveErrors;
    private final Map<UUID,VitalsTask> medicineCommits=new LinkedHashMap<>(),deathCommits=new LinkedHashMap<>(),areaHealCommits=new LinkedHashMap<>(),pulseCommits=new LinkedHashMap<>(),reviveCommits=new LinkedHashMap<>();
    private long areaHealApplied,areaHealDenied;
    private long vitalsCommits,vitalsCommitFailures;
    private final AdminInventories adminInventories;
    private record InventoryTransfer(int packet,InventoryPackets.Request request,int page){}
    private record QueuedDrop(int sequence,long life,Inventory.Address source,ItemStack expected){}
    private final InventoryTransferQueue<Session,QueuedDrop> itemDrops=new InventoryTransferQueue<>(64,256*1024,1024,4*1024*1024);
    private final InventoryTransferQueue<Session,InventoryTransfer> inventoryTransfers=new InventoryTransferQueue<>(256,512*1024,2048,8*1024*1024);
    private final ArrayBlockingQueue<Runnable> adminTasks=new ArrayBlockingQueue<>(64);
    private long noticesSent;
    private final ClientScreenshots screenshots=new ClientScreenshots();
    public ClientScreenshots screenshots(){return screenshots;}
    public CompletableFuture<Map<String,Object>> requestScreenshots(UUID request){
        var result=new CompletableFuture<Map<String,Object>>();
        try{adminTask(()->{try{
            var clients=sessions.values().stream().filter(s->s.ready).map(s->new ClientScreenshots.Client(s.incarnation,character(s),s.grant.name())).toList();
            result.complete(screenshots.begin(request,clients,client->{
                Session target=sessions.values().stream().filter(s->s.ready&&s.incarnation.equals(client.session())).findFirst().orElseThrow();
                enqueue(target,0,ScreenshotPackets.request());
            }));
        }catch(RuntimeException error){result.completeExceptionally(error);}});}catch(RuntimeException error){result.completeExceptionally(error);}
        return result;
    }
    private final Map<Integer,GameItems.Medicine> medicines;
    private final Map<String,Integer> statOrdinals;
    private final HealthRules healthRules;private final SicknessRules sicknessRules;private long sicknessTicks,sicknessHits,sicknessUpdates;
    private final StaminaRules staminaRules;
    private final WorldLoop world;
    private final Vehicles<Session> vehicles=new Vehicles<>();
    private final VehicleContacts<Session> vehicleContacts=new VehicleContacts<>();
    private final VehicleActions<Session> vehicleActions=new VehicleActions<>();
    private Map<BotKey,VehicleImpacts.Pending> vehicleBotImpacts;
    private int vehicleContactSequence;
    private final FpvDrones<Session> drones=new FpvDrones<>();
    private final Map<UUID,Set<Session>> droneObservers=new HashMap<>();
    private FpvExplosion fpvExplosion;
    private GameGrenades grenadeBridge;private final GrenadeOutbox grenadeOutbox;private final GrenadeAreaStore grenadeAreas;private final GrenadeCompletion grenadeCompletion;private final GrenadeAreaScenes grenadeAreaScenes;
    private final Map<Integer,GrenadeUse.Rules> boltRules;
    private final ItemStack defaultBolt;
    private final Map<Integer,GrenadePackets.Profile> grenadeProfiles=new HashMap<>();private final Map<Integer,GrenadeUse.Rules> grenadeUseRules=new HashMap<>();
    private final AreaRelations areaRelations;private final int continuousEffectKind,instantEffectKind;private final Map<Integer,BlastRules> blastRules=new HashMap<>();
    private final Map<Integer,List<GrenadeAreaProfile>> grenadeAreaProfiles=new HashMap<>(),enabledAreaProfiles=new HashMap<>();
    private static final class AreaScene {final GrenadeAreaStore.Activation activation;final int handle,index;CompletableFuture<GrenadeAreaScenes.Scene> prepared;GrenadeAreaScenes.Scene scene;float fraction=Float.NaN;final Map<Recipient,Integer> recipients=new HashMap<>();AreaScene(GrenadeAreaStore.Activation activation,int index,int handle){this.activation=activation;this.index=index;this.handle=handle;}}
    private record ShieldShot(Session shooter,AcceptedShot shot,GrenadeAreaScenes.ShieldContact contact,float damage,long admitted,UUID request,CompletableFuture<GrenadeAreaStore.ShieldHit> future){}
    private final ArrayDeque<ShieldShot> shieldShots=new ArrayDeque<>();private long shieldBlocked,shieldErrors;
    private CombatBarrierQueue combatBarriers;private final HordeCombat hordeCombat=new HordeCombat();
    private final Map<UUID,AreaScene> areaScenes=new LinkedHashMap<>();private int nextAreaHandle=Integer.MIN_VALUE;private long areaSceneAt,areaSceneSpawns,areaSceneRemovals;
    private final Map<Integer,String> grenadeUnavailable=new TreeMap<>();
    private static final class ThrownGrenade {final Session owner;final UUID character;final String name;final AreaRelations.Actor context;final int prediction;final GrenadePackets.Profile profile;int entity;final Set<Recipient> recipients=new HashSet<>();ThrownGrenade(Session owner,int prediction,GrenadePackets.Profile profile){this(owner,owner.grant.characterId(),owner.grant.name(),null,prediction,profile);}ThrownGrenade(Session owner,UUID character,String name,AreaRelations.Actor context,int prediction,GrenadePackets.Profile profile){this.owner=owner;this.character=character;this.name=name;this.context=context;this.prediction=prediction;this.profile=profile;}}
    private final Map<UUID,ThrownGrenade> thrownGrenades=new HashMap<>();
    /** Retain the last living native pose; a controller may reset posture when HP reaches zero. */
    private final Map<BotKey,World.View> livingBotPoses=new HashMap<>();
    private final Set<BotKey> emittedBotCorpses=new HashSet<>();
    private record GrenadeTarget(Session player,long life,PlayerClones.Clone<Session> cloneTarget,World.View bot,double[] position,Map<String,Float> stats,double height){
        GrenadeTarget(Session player,long life,PlayerClones.Clone<Session> cloneTarget,World.View bot,double[] position,Map<String,Float> stats){this(player,life,cloneTarget,bot,position,stats,1.8);}
    }
    private record GrenadeBlast(szserver.world.Grenades.Explosion event,List<GrenadeTarget> visible){}
    private record GrenadeBatch(List<szserver.world.Grenades.View> views,List<GrenadeBlast> blasts,List<szserver.world.Grenades.Saved> saved,szserver.world.MapObstructionAccess.Authorization geometry){
        GrenadeBatch(List<szserver.world.Grenades.View> views,List<GrenadeBlast> blasts,List<szserver.world.Grenades.Saved> saved){this(views,blasts,saved,null);}
    }
    private Map<UUID,GrenadeAreaStore.Activation> pendingPulseSources=Map.of();private long pulseApplied,pulseDenied;
    private CompletableFuture<List<GrenadeAreaStore.Activation>> grenadeAreaExpiry;private long grenadeAreaExpireAt;
    private CompletableFuture<GrenadeBatch> grenadePoll;private CompletableFuture<Void> grenadeSave;private CompletableFuture<Boolean> grenadeAck;private GrenadeBatch grenadeDelivery;private long grenadeRecovered;
    private CompletableFuture<List<szserver.world.ActorMineTrigger>> minePoll;
    private long mineExplosions,mineHits,minePollErrors;
    private void pollMines(){
        if(minePoll==null)minePoll=world.submit(w->{var events=w.mineExplosions().stream().limit(8).toList();for(var event:events)w.acknowledgeMine(event.id());return events;});
    }
    private void advanceMines(){
        if(minePoll==null||!minePoll.isDone())return;var future=minePoll;minePoll=null;
        List<szserver.world.ActorMineTrigger> events;try{events=future.join();}catch(CompletionException unavailable){minePollErrors++;return;}
        Map<UUID,Session> current=new HashMap<>();for(var session:sessions.values())if(session.ready)current.put(character(session),session);
        for(var event:events){
            mineExplosions++;double[] origin={event.position().x(),event.position().y(),event.position().z()};
            for(var hit:event.players()){
                Session victim=current.get(hit.character());
                if(victim!=null&&victim.incarnation.equals(hit.incarnation())&&victim.life==hit.life()&&victim.hp>0&&!victim.respawning&&victim.teleport==null&&victim.gameplayMode==PlayerRules.Mode.STALKER){damage(null,DeathSource.MINE,victim,hit.damage(),origin,null,new double[3],false);mineHits++;}
            }
            byte[] fx=Wire.dynamic("1155277618",event.profile().presentation(origin[0],origin[1],origin[2]));
            for(Session viewer:List.copyOf(sessions.values()))if(viewer.ready){double x=viewer.pos[0]-origin[0],z=viewer.pos[2]-origin[2];if(x*x+z*z<=256*256)enqueueOrRetire(viewer,fx);}
        }
    }
    private record Unjamming(long deadline,long life,int hand,UUID identity,ItemStack expected){}
    private long unjammingStarted,unjammingCompleted,unjammingCanceled,unjammingDenied;
    private long primaryLauncherShots,primaryLauncherDenied,underbarrelShots,underbarrelDenied,underbarrelReloads,underbarrelReloadCanceled;
    private long grenadeThrows,grenadeDenied,grenadeExplosions,grenadeHits,grenadePollErrors,grenadeHeldExplosions,grenadeUseCanceled,grenadePrepareDenied;
    private long fpvDenied,fpvExplosions;
    private final szserver.world.MapObstructionAccess fpvMap;private final FpvReceipts fpvReceipts;
    private final Map<UUID,FpvPlacementTask> fpvPlacements=new HashMap<>(),fpvPlacementIds=new HashMap<>();private long fpvPlaced;
    private static final class FpvPlacementTask {
        final Session owner;final UUID character;final FpvPackets.Request request;final long life,deadline;double[] operator;
        CompletableFuture<szserver.world.MapObstructionAccess.Authorization> geometry;final CompletableFuture<FpvReceipts.Admission> admission;
        boolean debitStarted;CompletableFuture<Void> receipt;String error;
        FpvPlacementTask(Session owner,UUID character,FpvPackets.Request request,CompletableFuture<szserver.world.MapObstructionAccess.Authorization> geometry,CompletableFuture<FpvReceipts.Admission> admission){this.owner=owner;this.character=character;this.request=request;this.geometry=geometry;this.admission=admission;life=owner.life;operator=owner.pos.clone();deadline=System.nanoTime()+8_000_000_000L;}
    }
    private final szserver.world.RegionTerrain regions;
    private final double[] spawn;
    private final Map<BotKey,Integer> botEntities=new HashMap<>();
    private final Map<BotKey,Float> botHeadings=new HashMap<>();
    private final ArrayBlockingQueue<Runnable> combatCompleted=new ArrayBlockingQueue<>(256);
    private final ConcurrentLinkedQueue<Runnable> barricadeCompleted=new ConcurrentLinkedQueue<>();
    private final java.util.concurrent.atomic.AtomicLong combatCompletionDrops=new java.util.concurrent.atomic.AtomicLong();
    private long botHits,botDeaths,botDamageErrors,blockedHits,visibilityErrors;

    private final ServerSocket gateway;
    private final DatagramSocket udp;
    private final Thread transport,acceptor;
    private final ThreadPoolExecutor logins=Workers.pool("gateway-login",4,32);
    private final CharacterSessions<Session> characterSessions=new CharacterSessions<>();
    private long authenticationOrder;
    private final ClientPackets nativePackets;
    private final GamePackets packets;
    private final TerrainProjection terrainProjection;
    private final ChunkStreamingSettings chunkSettings;
    private final ChunkManifests chunkManifests;private long manifestsSent,manifestEntries,manifestStale,manifestFailures,chunkCacheHits,chunkFullResponses,chunkDuplicateDemands,chunkDeferredDemands,chunkReleased,voidChunks;
    private final Map<InetSocketAddress,Session> sessions=new LinkedHashMap<>();
    private final byte[] starterMagazine;
    private final ConnectionRoutes routes;
    private volatile boolean running,closed;
    private volatile Map<String,Object> metrics=Map.of();
    private int tick;
    private long ownerSteps;
    private final Set<Session> ackPending=new HashSet<>();
    private long outboundReliableDatagrams,reliableUdpDatagrams,reliableUdpBytes,ackOnlyDatagrams,mixedAckDatagrams,acknowledgedSegments,chunkPayloadBytes;
    private long chunkPeakInFlight,chunkGapRetries;
    private long shortMovementTicks,fullMovementTicks,chunkBackgroundDeferred;
    private record ItemMotion(World.Vec position,World.Vec velocity) {}
    private long rejected,inputs,shots,hits,retries,retired,maxTickNanos,skipped,deaths,respawns,tileRefreshes,bulkBlockRefreshes;
    private final Map<String,Long> disconnectReasons=new LinkedHashMap<>();
    private final ArrayDeque<Map<String,Object>> recentDisconnects=new ArrayDeque<>();
    private long ownerStarted,lastTickBegin,maxTickGapNanos,maxTickLateNanos,maxReceiveNanos,maxCompletionNanos,maxSocketWaitNanos;
    private final ArrayDeque<Map<String,Object>> lateTicks=new ArrayDeque<>();
    private final ArrayDeque<ParseTarget> parseReady=new ArrayDeque<>();
    private final ArrayDeque<Map<String,Object>> slowPackets=new ArrayDeque<>();
    private long maxApplicationNanos,applicationBudgetYields;
    private Map<String,Object> lastShot=Map.of();
    private Map<String,Object> lastReload=Map.of();private final Map<Integer,Long> applicationCounts=new HashMap<>();
    private Map<String,Object> lastMelee=Map.of();
    private final Map<Integer,Long> unknown=new HashMap<>();private final Map<Integer,Long> datagrams=new HashMap<>();private long connectionMismatch;
    private final CharacterDeletions characterDeletions;
    private final SecureRandom random=new SecureRandom();
    private long maxHelloCookieNanos,maxHelloSessionNanos,maxHelloChallengeNanos;
    public GameServer(Path root,Path data,Path runtime,Path registry,int httpPort,int gatewayPort,int udpPort,WorldLoop world,szserver.world.Terrain terrain,double[] spawn,CommandService commands,Set<UUID> worldEditors)throws Exception{
        this(root,data,runtime,registry,httpPort,gatewayPort,udpPort,world,terrain,spawn,commands,worldEditors,PlayerRules.development());
    }
    public GameServer(Path root,Path data,Path runtime,Path registry,int httpPort,int gatewayPort,int udpPort,WorldLoop world,szserver.world.Terrain terrain,double[] spawn,CommandService commands,Set<UUID> worldEditors,PlayerRules playerRules)throws Exception{
        this(root,data,runtime,registry,httpPort,gatewayPort,udpPort,world,terrain,spawn,commands,worldEditors,playerRules,ConnectionRoutes.loopback(gatewayPort,udpPort));
    }
    public GameServer(Path root,Path data,Path runtime,Path registry,int httpPort,int gatewayPort,int udpPort,WorldLoop world,szserver.world.Terrain terrain,double[] spawn,CommandService commands,Set<UUID> worldEditors,PlayerRules playerRules,ConnectionRoutes routes)throws Exception{
        this(root,data,runtime,registry,httpPort,gatewayPort,udpPort,world,terrain,spawn,commands,worldEditors,playerRules,routes,ChunkStreamingSettings.defaults());
    }
    public GameServer(Path root,Path data,Path runtime,Path registry,int httpPort,int gatewayPort,int udpPort,WorldLoop world,szserver.world.Terrain terrain,double[] spawn,CommandService commands,Set<UUID> worldEditors,PlayerRules playerRules,ConnectionRoutes routes,ChunkStreamingSettings chunkSettings)throws Exception{
        this(root,data,runtime,registry,httpPort,gatewayPort,udpPort,world,terrain,spawn,commands,worldEditors,playerRules,routes,chunkSettings,FpvPlacementSettings.defaults(registry));
    }
    public GameServer(Path root,Path data,Path runtime,Path registry,int httpPort,int gatewayPort,int udpPort,WorldLoop world,szserver.world.Terrain terrain,double[] spawn,CommandService commands,Set<UUID> worldEditors,PlayerRules playerRules,ConnectionRoutes routes,ChunkStreamingSettings chunkSettings,FpvPlacementSettings fpvSettings)throws Exception{
        this(root,data,runtime,registry,httpPort,gatewayPort,udpPort,world,terrain,spawn,commands,worldEditors,playerRules,routes,chunkSettings,fpvSettings,true);
    }
    /** Prepare native codecs, inventories, stores and bound sockets without starting gameplay. */
    private final szserver.voice.VoiceTokens voiceTokens;

    public GameServer(Path root,Path data,Path runtime,Path registry,int httpPort,int gatewayPort,int udpPort,WorldLoop world,szserver.world.Terrain terrain,double[] spawn,CommandService commands,Set<UUID> worldEditors,PlayerRules playerRules,ConnectionRoutes routes,ChunkStreamingSettings chunkSettings,FpvPlacementSettings fpvSettings,boolean autoStart)throws Exception{
        this(root,data,runtime,registry,httpPort,gatewayPort,udpPort,world,terrain,spawn,commands,worldEditors,playerRules,routes,chunkSettings,fpvSettings,autoStart,null);
    }

    public GameServer(Path root,Path data,Path runtime,Path registry,int httpPort,int gatewayPort,int udpPort,WorldLoop world,szserver.world.Terrain terrain,double[] spawn,CommandService commands,Set<UUID> worldEditors,PlayerRules playerRules,ConnectionRoutes routes,ChunkStreamingSettings chunkSettings,FpvPlacementSettings fpvSettings,boolean autoStart,szserver.voice.VoiceTokens voiceTokens)throws Exception{
        this(root,data,runtime,registry,httpPort,gatewayPort,udpPort,world,terrain,spawn,commands,worldEditors,playerRules,routes,chunkSettings,fpvSettings,autoStart,voiceTokens,null);
    }

    public GameServer(Path root,Path data,Path runtime,Path registry,int httpPort,int gatewayPort,int udpPort,WorldLoop world,szserver.world.Terrain terrain,double[] spawn,CommandService commands,Set<UUID> worldEditors,PlayerRules playerRules,ConnectionRoutes routes,ChunkStreamingSettings chunkSettings,FpvPlacementSettings fpvSettings,boolean autoStart,szserver.voice.VoiceTokens voiceTokens,szserver.world.ResidentCharacterState saved)throws Exception{
        this.voiceTokens=voiceTokens;
        boolean resident=saved!=null;
        szserver.client.NpcVisuals.prepare(runtime);
        NpcEditorHooks.prepare(this,data,runtime);
        ArrayDeque<AutoCloseable> rollback=new ArrayDeque<>();List<Thread> started=new ArrayList<>();rollback.push(screenshots);
        try{
        rollback.push(()->Workers.stop(logins));
        // SecureRandom lazily seeds on first use; keep that cold path off the game owner.
        random.nextBytes(new byte[20]);UUID.randomUUID();
        locationName=new WorldLocationName(data);rollback.push(locationName);
        this.routes=Objects.requireNonNull(routes);this.chunkSettings=Objects.requireNonNull(chunkSettings);
        // Prepare the same session/challenge call sites before the transport owner receives its first hello.
        challengeBytes(new Session(new InetSocketAddress("127.0.0.1",0),0,0,new byte[20],this.chunkSettings));
        this.playerRules=Objects.requireNonNull(playerRules);this.fpvUseSettings=Objects.requireNonNull(fpvSettings);
        this.commands=Objects.requireNonNull(commands);this.worldEditors=Set.copyOf(worldEditors);
        sceneAccess=new szserver.commands.SceneAccess(world,commands);rollback.push(sceneAccess);
        healthRules=HealthRules.read(com.google.gson.JsonParser.parseString(szserver.util.ItemResources.gameplaySettings(root.resolve("fixtures/artifact-settings.json"))).getAsJsonObject());
        this.world=Objects.requireNonNull(world);this.regions=terrain instanceof szserver.world.RegionTerrain r?r:null;if(regions!=null){regions.readIndex();baseCopies=regions.baseCopies();}this.spawn=spawn.clone();
        Path liveConfigs=root.resolve("resources/configs");
        var anomalyResources=GameResources.isFile(liveConfigs.resolve("assets/anomalies/anomaly_config.json"))?liveConfigs:world.actorMotion() instanceof NativeActorMotion nativeMotion&&nativeMotion.anomalyResources()!=null?nativeMotion.anomalyResources():fpvSettings.boxes();anomalies=new AnomalySimulation(new Random(),szserver.world.NativeAnomalyDefaults.damage(anomalyResources));
        var sceneDefinitions=regions==null?szserver.world.SceneArchiveCatalog.active(root.resolve("resources/configs")).names():regions.collisionDefinitions();
        fpvMap=new szserver.world.MapObstructionAccess(world,terrain,fpvSettings.boxes(),fpvSettings.baseBytes(),fpvSettings.editedBytes(),sceneDefinitions);rollback.push(fpvMap);zombies=new ZombieHorde(world,commands,fpvMap);living=new LivingWorld(world,commands,fpvMap,at->worldLoot==null?null:worldLoot.locationKey(at.x(),at.z()),data.resolve("living-world.json"));fighters=Fighters.load(data);frostCrew=Fighters.load(data);frostCrew.guards=true;living.fighters=fighters;living.allies=frostCrew;fighters.resistance=item->property(item,"bullet_dmg_factor");fighters.rank=this::gearRank;living.enemy=this::fighterEnemy;living.party=id->{for(Session p:sessions.values())if(p.grant!=null&&character(p).equals(id)){Long own=squads.id(p.incarnation);return own==null||own<0?id:(Object)own;}return id;};economyConfigs=root.resolve("resources/configs");economy=new Economy(economyConfigs);adminMenu=new AdminMenu(data.resolve("admin-menu.json"),economyConfigs,this::charactersOf);baseScreens=new BaseScreens(economyConfigs);contracts=new Contracts(data.resolve("contracts.json"),data.resolve("contracts-state.json"));reputation=new Reputation(economyConfigs,data.resolve("reputation-rules.json"),data.resolve("reputation.json"));friends=new Friends(data.resolve("friends.json"));quests=new NpcQuests(data.resolve("npc-quests.json"),data.resolve("npc-quests-state.json"));traders=new Traders(economy,economyConfigs);worldLoot=new WorldLoot(economyConfigs,economy);living.locations(worldLoot::locationName);hazards=new Hazards(data,economyConfigs);prepareLoot(data,sceneDefinitions);worldEvents=new WorldEvents(economyConfigs,worldLoot);worldEvents.friend=(v,faction)->!fighterEnemy(faction,(Session)v);worldEvents.base=(v,inside)->{var guest=(Session)v;guest.secureLoot=inside&&(guest.secureLoot||!guest.inBase);if(guest.inBase!=inside&&guest.gameplayMode==PlayerRules.Mode.STALKER)guest.greenUntil=System.currentTimeMillis()+GreenZone.SECONDS*1000L;if(inside&&!guest.inBase&&guest.nightVision){enqueue(guest,0,Wire.dynamic("260285134",new byte[]{0}));nightVision(guest,false);}guest.inBase=inside;enqueue((Session)v,0,GamePackets.attributes(tick,0,Map.of(STORAGE_HERE,new byte[]{(byte)(inside?1:0)})));};border=new WorldBorder(economyConfigs);worldEvents.credit=(v,location)->Reputation.baseFor(location,((Session)v).faction);knockRules=Knockdown.Rules.load(economyConfigs);knockItems.putAll(Knockdown.items(economyConfigs));living.downed=id->sessions.values().stream().anyMatch(s->s.knock.down()&&s.grant!=null&&character(s).equals(id));living.downedRange=knockRules.enemyRange();savePoints=new SavePoints(economyConfigs);worldEvents.standing=(v,base)->{visited((Session)v,base);return reputationBanner((Session)v,base);};baseSounds=new BaseSounds(data,economyConfigs,soundAssets(),mapSounds());
        footsteps=new Footsteps(economyConfigs,(x,y,z)->world.submit(w->new int[]{block(w,x,y,z),block(w,x,y-1,z),block(w,x,y-2,z)}));dialogues=new Dialogues(data.resolve("dialogues.json"));fpvReceipts=resident?FpvReceipts.inMemory():new FpvReceipts(data);rollback.push(fpvReceipts);
        if(world.beforeStart())world.bootstrap(w->{w.actorMaps(fpvMap);return true;});else world.submit(w->{w.actorMaps(fpvMap);return true;}).get(5,TimeUnit.SECONDS);
        String worldIdentity=regions==null?"flat:arena-v1":regions.identity();
        locations=resident?CharacterLocations.resident(data,worldIdentity,saved.locationRows()):new CharacterLocations(data,worldIdentity);rollback.push(locations);factionChoice=new FactionChoice(root.resolve("resources/configs"));allianceState=new AllianceState(data);rollback.push(allianceState);warps=new szserver.persistence.WarpStore(data);rollback.push(warps);environment=commands.environment();environmentAccess=new EnvironmentAccess(environment,new szserver.persistence.WeatherConfigurations(data,runtime,root.resolve("resources/configs")),regions);rollback.push(environmentAccess);
        packets=new GamePackets(root.resolve("fixtures/world-ready.b64"));nativePackets=new ClientPackets(runtime);rollback.push(nativePackets);nativePackets.input(Wire.bytes(o->{o.writeByte(7);o.writeFloat(0);o.writeInt(0);o.write(new byte[8]);o.writeInt(0);o.writeDouble(.5);o.writeDouble(1);o.writeDouble(.5);o.writeFloat(0);o.writeFloat(0);o.writeInt(1);o.writeInt(0);o.writeInt(1);o.writeFloat(.05f);o.writeByte(0);}),false);
        NativeSocialPackets.verify(nativePackets);
        try{nativePackets.roundTrip(DialogPackets.OPEN_CLASS,DialogPackets.traderGreeting(1,1001,"Торговец","Здорово, сталкер.","Давай глянем, что ты продаешь."));nativePackets.roundTrip(DialogPackets.OPEN_CLASS,DialogPackets.open(1,false,new DialogPackets.Dialog(1002,"","Есть пара дел.\\nВыбирай.","Торговец",List.of(DialogPackets.Option.of(10,"Шавки",DialogPackets.ROLE),DialogPackets.Option.of(3,"Работа",DialogPackets.ROLE),DialogPackets.Option.of(9,"Мне пора идти.",DialogPackets.QUIT))),Map.of(10,new DialogPackets.Decoration(DialogPackets.ICON_AVAILABLE_QUEST,null,"— 3000 ₽",false),3,DialogPackets.Decoration.special("task"),9,DialogPackets.Decoration.of(DialogPackets.ICON_CLOSE_DIALOG)),DialogPackets.Camera.DEFAULT));dialogsEnabled=true;}
        catch(Throwable error){dialogsEnabled=false;dialogError="selfcheck: "+error;}
        try{byte[] spoken=DialogPackets.open(1,false,new DialogPackets.Dialog(1003,"","Запись","",List.of(option(SLOT_LEAVE,"Хватит.",DialogPackets.QUIT)),new String[]{"tutorial_3","event:/tutorial_3/all_persons/gans_1_0","raw"}),Map.of(),DialogPackets.Camera.DEFAULT);nativePackets.roundTrip(DialogPackets.OPEN_CLASS,spoken);dialogVoices=true;}
        catch(Throwable error){dialogVoices=false;}
        try{ // self-check: contract window
            byte[] window=ContractPackets.list(ContractPackets.sample(System.currentTimeMillis()));if(!Arrays.equals(nativePackets.roundTrip(ContractPackets.LIST,window),window))throw new IllegalStateException("mismatch");boardsEnabled=true;
        }catch(Throwable error){boardError="selfcheck: "+error;}
        try{ // self-check: PDA quest packets, quests stay off if it fails
            var st=new QuestPackets.Status(10001,"Проверка",QuestPackets.COMMON,QuestPackets.ALL_GOALS,List.of(QuestPackets.Goal.line("Убить слепых псов: 1/3"),QuestPackets.Goal.items("Хвост",1,2)),null,0,0);
            var checks=new LinkedHashMap<String,byte[]>();checks.put(QuestPackets.STATUS_CLASS,QuestPackets.activeQuestStatus(st));
            checks.put(QuestPackets.LOG_CLASS,QuestPackets.questLog(Map.of("Контракты",List.of(10001)),Map.of(),List.of(new QuestPackets.Entry(st,"Описание","5000 руб.")),false));
            checks.put(QuestPackets.WAYPOINTS_CLASS,QuestPackets.waypointsSync(Map.of(10001,List.of(new QuestPackets.Marker(10001,QuestPackets.COMMON,"Сдать заказ","Сидорович",1f,2f,3f,0f,false,true,true,true,10001,0,0)))));
            checks.put(QuestPackets.VISIBILITY_CLASS,QuestPackets.waypointsVisibility(List.of(10001)));
            for(var e:checks.entrySet()){byte[] back=nativePackets.roundTrip(e.getKey(),e.getValue());if(!Arrays.equals(back,e.getValue()))throw new IllegalStateException("mismatch "+e.getKey());}
            questsEnabled=true;
        }catch(Throwable error){questsEnabled=false;questError="selfcheck: "+error;}
        try{ // self-check: map markers, event panel, base banner
            for(byte[] frame:worldEvents.samples()){var framed=java.nio.ByteBuffer.wrap(frame);Wire.varint(framed);Wire.varint(framed);var payload=Wire.input(Arrays.copyOfRange(frame,framed.position(),frame.length));String type=payload.readUTF();byte[] body=payload.readAllBytes();
                if(!Arrays.equals(nativePackets.roundTrip(type,body),body))throw new IllegalStateException("mismatch "+type);}
        }catch(Throwable error){worldEvents.disable("selfcheck: "+error);System.err.println("[world-events] "+error);}
        try{ // self-check: sound packets
            for(byte[] frame:baseSounds.samples()){var framed=java.nio.ByteBuffer.wrap(frame);Wire.varint(framed);Wire.varint(framed);var payload=Wire.input(Arrays.copyOfRange(frame,framed.position(),frame.length));String type=payload.readUTF();byte[] body=payload.readAllBytes();
                if(!Arrays.equals(nativePackets.roundTrip(type,body),body))throw new IllegalStateException("mismatch "+type);}
        }catch(Throwable error){baseSounds.disable("selfcheck: "+error);System.err.println("[base-sounds] "+error);}
        try{ // self-check: item toast, plain text if it fails
            byte[] frame=NativeSocialPackets.itemNotice("Трофей ×1",1,10_000,new UUID(1,2));var framed=java.nio.ByteBuffer.wrap(frame);Wire.varint(framed);Wire.varint(framed);
            var payload=Wire.input(Arrays.copyOfRange(frame,framed.position(),frame.length));String type=payload.readUTF();nativePackets.roundTrip(type,payload.readAllBytes());lootStackToast=true;
        }catch(Throwable error){lootStackToast=false;lootToastError=String.valueOf(error);}
        try{ // self-check: barter window, barter links stay hidden if it fails
            var probe=new Traders.Barter(0,"trader_selfcheck","group",2,1,1,List.of(new Traders.BarterOffer(List.of(new int[]{1,3},new int[]{2,1}),"money",25000),new Traders.BarterOffer(List.of(new int[]{2,5}),"money",0)),true,10,0,"default");
            byte[] body=Traders.barterBody(probe,1,"Торговец",new Traders.Extra(true,new PersonalLimits.Limit("probe",1),1));
            if(!Arrays.equals(nativePackets.roundTrip("1272069765",body),body))throw new IllegalStateException("barter mismatch");
            Traders.bartersEnabled=true;
        }catch(Throwable error){Traders.bartersEnabled=false;var sb=new StringBuilder("selfcheck:");for(Throwable t=error;t!=null;t=t.getCause())sb.append(" <- ").append(t);if(error.getCause()!=null)for(var f:java.util.Arrays.copyOf(error.getCause().getStackTrace(),Math.min(4,error.getCause().getStackTrace().length)))sb.append(" @").append(f);barterError=sb.toString();}
        try{ // self-check: barter tree, ESC opens the trade list if it fails
            var settlement=List.of(BarterTreePackets.Settlement.simple("rostok",99,true));var ids=List.of("trader_rostok_stalker");
            byte[] push=BarterTreePackets.openTree("default",settlement,ids,ids.get(0)),reply=BarterTreePackets.treeReply(1,settlement,ids),storage=BarterTreePackets.emptyStorageReply(2);
            if(!Arrays.equals(nativePackets.roundTrip(BarterTreePackets.OPEN_CLASS,push),push)||!Arrays.equals(nativePackets.roundTrip(BarterTreePackets.RPC_REPLY_CLASS,reply),reply)||!Arrays.equals(nativePackets.roundTrip(BarterTreePackets.RPC_REPLY_CLASS,storage),storage))throw new IllegalStateException("tree mismatch");
            treeEnabled=true;
        }catch(Throwable error){treeEnabled=false;treeError="selfcheck: "+error+(error.getCause()==null?"":" <- "+error.getCause());}
        ejection=new EjectionCycle(root.resolve("resources/configs"));emissions=new EmissionSchedule(data.resolve("events.json"));emissions.load(ejection,System.currentTimeMillis(),!Files.exists(data.resolve("local-accounts.json")));RustDialect.lastEmissionEnd=emissions.lastEnd;
        try{storm=new Snowstorm(data.resolve("events.json"),root.resolve("resources/configs"));storm.load(System.currentTimeMillis(),nextEmission());winter=storm.winterNow(System.currentTimeMillis());stormFrame=stormFrame();living.frost=at->storm.active()&&storm.coldAt(at)!=null;}
        catch(Exception missing){storm=null;System.err.println("[Snowstorm] "+missing);}
        if(regions!=null)skyLight=regions.skyLight();
        nativePackets.roundTrip("738572698",new byte[0]);
        nativePackets.roundTrip("306768345",nativePackets.playerProfile("Player","stalkers","BSCPCRAFT",0,0,new byte[0],Map.of(),new JsonObject(),true));
        fpvExplosion=new FpvExplosion(root.resolve("fixtures/fpv-fab100.bin"));nativePackets.roundTrip(FpvExplosion.PACKET,fpvExplosion.body(new FpvPackets.Vector(0,64,0)));staminaRules=nativePackets.staminaRules();terrainProjection=new TerrainProjection(world,regions,packets,TerrainProjection.STREAM_CACHE_ENTRIES);rollback.push(terrainProjection);nativeBlocks=new NativeBlockAccess(world,regions,terrainProjection,commands);rollback.push(nativeBlocks);nativePackets.roundTrip("146340354",new byte[20]);
        chunkManifests=new ChunkManifests(world,regions,packets);rollback.push(chunkManifests);nativePackets.roundTrip("1980173742",ChunkManifestPackets.body(List.of()));nativePackets.roundTrip("297896610",ChunkManifestPackets.body(List.of()));szserver.client.ChunkDistancePackets.warm(nativePackets,chunkSettings.distance());
        // No factory construction/codec cold path in the transport owner.
        try(GameItems items=new GameItems(runtime,registry)){byte[] empty=items.create(20004,new JsonObject());starterMagazine=items.magazine(empty,12714,30);}
        inventories=new GameInventory(root,data,runtime,registry,0,saved);rollback.push(inventories);cardDesigns=inventories.catalog().cardDesigns();itemWorld=regions==null?"flat:arena-v1":regions.identity();worldItems=new szserver.world.WorldItems(fpvMap,itemWorld,entityIds::actor);rollback.push(worldItems);if(fpvSettings.toggleItemId()!=0)inventories.catalog().get(fpvSettings.toggleItemId());GrenadePackets.verifyRelease(root,runtime);LauncherPackets.verifyRelease(root,runtime);UnderbarrelPackets.verifyRelease(root,runtime);
        for(var e:inventories.explosives().entrySet())try{var definition=inventories.catalog().get(e.getKey()).properties();blastRules.put(e.getKey(),nativePackets.blastRules(definition.has("explosive_props")?definition.getAsJsonObject("explosive_props"):definition));var areas=nativePackets.grenadeAreas(e.getKey(),definition);if(!areas.isEmpty()){grenadeAreaProfiles.put(e.getKey(),areas);throw new IllegalArgumentException("grenade_area_gameplay_pending");}var profile=nativePackets.grenadeProfile(definition);if(e.getValue().radius()>128)throw new IllegalArgumentException("grenade_radius_budget");var use=nativePackets.grenadeUse(e.getKey(),definition);grenadeProfiles.put(e.getKey(),profile);grenadeUseRules.put(e.getKey(),use);}catch(IllegalArgumentException unsupported){grenadeUnavailable.put(e.getKey(),unsupported.getMessage());}
        boltRules=inventories.warmBolts();
        defaultBolt=inventories.defaultBolt();
        if(!boltRules.containsKey(defaultBolt.id()))throw new IllegalStateException("native_default_bolt_unregistered");
        SicknessPackets.verify(root,runtime,liveConfigs);
        AreaRelations.verify(root,runtime,liveConfigs);
        try(ClientSceneCodec codec=new ClientSceneCodec(runtime,liveConfigs)){
            sicknessRules=codec.sicknessRules();
            areaRelations=codec.areaRelations();
            continuousEffectKind=codec.grenadeEffectKind(false);
            instantEffectKind=codec.grenadeEffectKind(true);
        }
        for(var profile:sicknessRules.profiles())nativePackets.roundTrip(SicknessPackets.UPDATE,SicknessPackets.body(profile,sicknessRules.empty(profile.kind()),0,0));
        inventories.pulseProfiles(grenadeAreaProfiles);
        Set<Integer> effectOnlyAreas=new HashSet<>();for(int id:List.of(12359,12404)){var definition=inventories.catalog().get(id).properties();if(definition.has("has_effect")&&definition.get("has_effect").getAsBoolean()&&!definition.has("effect_aoe_object")&&!definition.has("effect_aoe")&&!definition.has("effects_aoe"))effectOnlyAreas.add(id);}
        grenadeAreaScenes=new GrenadeAreaScenes(root,runtime,registry,fpvSettings.boxes(),sceneDefinitions,grenadeAreaProfiles,inventories.explosives(),regions==null?null:regions.sceneResources(),effectOnlyAreas);rollback.push(grenadeAreaScenes);
        for(int item:grenadeAreaScenes.items())try{var definition=inventories.catalog().get(item).properties();var profile=nativePackets.grenadeProfile(definition);var use=nativePackets.grenadeUse(item,definition);grenadeProfiles.put(item,profile);grenadeUseRules.put(item,use);enabledAreaProfiles.put(item,grenadeAreaProfiles.get(item));grenadeUnavailable.remove(item);}catch(IllegalArgumentException unsupported){grenadeUnavailable.put(item,unsupported.getMessage());}
        nativePackets.roundTrip(GrenadeAreaPackets.REMOVE,Wire.bytes(out->out.writeInt(Integer.MIN_VALUE)));
        grenadeOutbox=resident?GrenadeOutbox.inMemory():new GrenadeOutbox(data,worldIdentity);rollback.push(grenadeOutbox);if(!resident)inventories.repairGrenadeReceipts(grenadeOutbox);
        grenadeAreas=resident?GrenadeAreaStore.inMemory():new GrenadeAreaStore(data,worldIdentity);rollback.push(grenadeAreas);grenadeCompletion=new GrenadeCompletion(grenadeOutbox,grenadeAreas);grenadeCompletion.recover(System.currentTimeMillis());grenadeBridge=new GameGrenades(inventories,world,grenadeOutbox,grenadeAreas,enabledAreaProfiles);
        combatBarriers=new CombatBarrierQueue((from,to,at)->grenadeAreaScenes.shieldContact(grenadeAreas.states(),from,to,at),grenadeAreas::hitShield);
        for(var area:grenadeAreas.states())grenadeAreaScenes.validate(area);
        for(var restored:grenadeOutbox.states()){
            var receipt=restored.receipt();var profile=grenadeProfiles.get(receipt.item());var explosive=inventories.explosives().get(receipt.item());
            if(profile==null||explosive==null)throw new IllegalArgumentException("grenade_restore_unsupported_item:"+receipt.item());
            if(world.beforeStart())world.bootstrap(w->{w.grenades().restore(receipt.character().toString(),explosive,receipt.flight(),restored.saved());return true;});
            else world.submit(w->{w.grenades().restore(receipt.character().toString(),explosive,receipt.flight(),restored.saved());return true;}).get(5,TimeUnit.SECONDS);
            thrownGrenades.put(receipt.projectile(),new ThrownGrenade(null,receipt.character(),receipt.name(),receipt.ownerContext(),-1,profile));grenadeRecovered++;
        }
        nativePackets.roundTrip(GrenadePackets.START,new byte[4]);nativePackets.roundTrip(GrenadePackets.THROW,new byte[16]);nativePackets.roundTrip(GrenadePackets.UPDATE,new byte[28]);nativePackets.roundTrip(GrenadePackets.PREDICTION,new byte[8]);
        var marketRows=inventories.characterState().marketState().get(30,TimeUnit.SECONDS);
        economy.restore(data.resolve("economy.json"),marketRows);
        post=new PostOffice(data.resolve("post.json"),marketRows);
        contracts.restore(marketRows);
        market=new MarketSettlement(inventories.characterState(),economy,post,contracts,
            resident?saved::persistedInventory:()->Long.MAX_VALUE,
            ()->world.submit(w->world.residentMap().save()).thenCompose(save->save),
            warning->{for(var player:readySessions())enqueue(player,0,GamePackets.chat(warning));});
        energy.restore(marketRows);market.also(energy::drainChanges);
        market.finish(); // import legacy rows before accepting any connections
        inventories.beforeSeal(market::finish);
        care=new ItemCare(inventories.catalog(),data.resolve("services.json"));artefactWork=new ArtefactWork(inventories.catalog(),care);energy.perSecond=care.energyPerSecond;energy.capacity=care.energyCapacity;upgrades=new Upgrades(inventories.catalog(),economyConfigs);medicines=inventories.medicines();statOrdinals=inventories.statOrdinals();accounts=new LocalAccounts(httpPort,routes,data.resolve("local-accounts.json"),inventories::lobbyPreview,inventories::ensureDefaults,false);rollback.push(accounts);accounts.moneySource(id->economy.balance(id));accounts.placeSource(this::placeKey);accounts.lastLoginSource(id->{var person=friends==null?null:friends.person(id);return person==null?0:person.seen();});economy.onChange(this::pushMoney);gateway=new ServerSocket();rollback.push(gateway);gateway.bind(new InetSocketAddress(routes.bindAddress(),gatewayPort),32);udp=new DatagramSocket(null);rollback.push(udp);udp.bind(new InetSocketAddress(routes.bindAddress(),udpPort));udp.setReceiveBufferSize(4*1024*1024);udp.setSoTimeout(2);
        CreativeGiveHooks.bind(this);
        adminInventories=new AdminInventories(data,inventories,accounts::characterExists,this::adminTask,this::syncAdminInventory,resident);rollback.push(adminInventories);commands.bindPlayerInventories(adminInventories);
        rollback.push(()->commands.unbindPlayerInventories(adminInventories));
        characterDeletions=new CharacterDeletions(inventories,locations,this::adminTask,id->{for(Session active:new ArrayList<>(sessions.values()))if(active.grant!=null&&id.equals(active.grant.characterId()))remove(active);});rollback.push(characterDeletions);
        accounts.bindCharacterDeletion(characterDeletions::prepare);
        accounts.recoverCharacterDeletions(id->inventories.deleteOffline(id).thenCompose(ignored->locations.deleteCharacter(id))).get(30,TimeUnit.SECONDS);
        inventories.repairVitalsReceipts(locations);
        if(resident)saved.attach(inventories.characterState(),locations);
        acceptor=new Thread(this::accept,"gateway-accept");acceptor.setDaemon(true);transport=new Thread(this::run,"native-game-owner");transport.setDaemon(true);started.add(acceptor);started.add(transport);if(autoStart)start();
        System.out.println("Native arena HTTP="+httpPort+" TCP="+gatewayPort+" UDP="+udpPort);
        rollback.clear();
        }catch(Exception|Error failure){running=false;while(!rollback.isEmpty())try{rollback.pop().close();}catch(Throwable cleanup){if(cleanup!=failure)failure.addSuppressed(cleanup);}for(Thread thread:started)try{thread.join(2000);}catch(InterruptedException cleanup){Thread.currentThread().interrupt();failure.addSuppressed(cleanup);}throw failure;}
    }
    private StatTuning statTuning;
    public synchronized void configureMods(String raw, Path data)throws IOException{
        if(raw.isBlank())return;
        if(running||closed||raw.length()>65536)throw new IllegalArgumentException("invalid_server_mod_manifest");
        var manifest=com.google.gson.JsonParser.parseString(raw).getAsJsonObject();
        if(manifest.get("format").getAsInt()!=1||manifest.getAsJsonArray("mods").size()>256)
            throw new IllegalArgumentException("invalid_server_mod_manifest");
        for(var row:manifest.getAsJsonArray("mods"))if(row.getAsJsonObject().get("id").getAsString().equals("stat-tuning"))
            statTuning=new StatTuning(data.resolve("stat-tuning.json"),statOrdinals.keySet());
        accounts.serverMods(manifest);
    }
    public synchronized void start()throws IOException{
        if(closed||transport.getState()!=Thread.State.NEW)throw new IllegalStateException("game_already_started_or_closed");
        if(world.beforeStart())world.start();running=true;
        try{acceptor.start();transport.start();accounts.start();}
        catch(RuntimeException|Error failure){running=false;for(AutoCloseable socket:List.of(gateway,udp))try{socket.close();}catch(Exception cleanup){failure.addSuppressed(cleanup);}throw failure;}
    }
    public Map<String,Object> metrics(){var view=new LinkedHashMap<String,Object>(metrics);view.put("running",running);view.put("closed",closed);view.put("listenerPorts",Map.of("http",accounts.port(),"gateway",gateway.getLocalPort(),"world",udp.getLocalPort()));view.put("adminInventory",adminInventories.metrics());return Collections.unmodifiableMap(view);}
    public List<String> connectedPlayerNames(){
        if(!(metrics.get("players") instanceof List<?> players))return List.of();
        return players.stream().filter(Map.class::isInstance).map(Map.class::cast)
                .map(row->row.get("name")).filter(String.class::isInstance).map(String.class::cast).toList();
    }
    public LocalAccounts developmentAccounts(){return accounts;}
    public CharacterLocations developmentLocations(){return locations;}
    public boolean healthy(){return running&&!closed&&environmentAccess.configurations.healthy()&&grenadeAreaScenes.healthy()&&grenadeBridge.healthy()&&acceptor.isAlive()&&transport.isAlive()&&accounts.healthy()&&locations.healthy()&&inventories.healthy()&&adminInventories.healthy()&&warps.healthy()&&environment.healthy()&&fpvMap.healthy()&&fpvReceipts.healthy()&&(regions==null||regions.healthy());}
    public boolean ready(){return healthy()&&fpvMap.ready()&&(regions==null||regions.ready());}
    /** Sends a HUD toast to one player, or to everyone when player is null; returns the number of receivers. */
    private int notifyPlayers(String player,Notices.Notice notice){
        byte[] frame=NativeSocialPackets.notification(notice,System.currentTimeMillis());int sent=0;
        for(Session peer:List.copyOf(sessions.values()))if(peer.ready&&(player==null||peer.grant.name().equalsIgnoreCase(player))){enqueueOrRetire(peer,frame);sent++;}
        if(player!=null&&sent==0)throw new IllegalArgumentException("Игрок не в сети: "+player);
        noticesSent+=sent;return sent;
    }
    public CompletableFuture<Integer> notifyAsync(String player,Notices.Notice notice){
        var result=new CompletableFuture<Integer>();
        try{adminTask(()->{try{result.complete(notifyPlayers(player,notice));}catch(RuntimeException error){result.completeExceptionally(error);}});}catch(RuntimeException error){result.completeExceptionally(error);}
        return result;
    }
    /** Admin: floor check of all dens, or a virtual observer that activates one area. */
    public CompletableFuture<Map<String,Object>> checkCampsAsync(){
        var result=new CompletableFuture<Map<String,Object>>();
        try{adminTask(()->{try{living.checkDens();living.checkTraders();result.complete(Map.of("started",true,"result","GET /health game livingWorld.camps.check"));}catch(RuntimeException error){result.completeExceptionally(error);}});}catch(RuntimeException error){result.completeExceptionally(error);}
        return result;
    }
    /** Admin: effect of the infection volumes at a point (y = feet). */
    public CompletableFuture<Map<String,Object>> infectionAsync(double x,double y,double z){
        return fpvMap.hazards(new szserver.world.SceneCollision.Box(x-32,y-32,z-32,x+32,y+32,z+32)).thenApply(zones->{
            var out=new TreeMap<String,Object>();String location=worldLoot==null?null:worldLoot.locationKey(x,z);
            hazards.doses(zones,location,x,y+.9,z).forEach((kind,dose)->out.put(kind,Map.of("strength",dose.strength(),"level",dose.level())));
            return Map.<String,Object>of("doses",out,"zonesNear",zones.size(),"location",location==null?"":location);
        });
    }
    public CompletableFuture<Map<String,Object>> observeCampsAsync(double x,double y,double z,int seconds){
        var result=new CompletableFuture<Map<String,Object>>();
        try{adminTask(()->{try{living.observe(new World.Vec(x,y,z),seconds,System.nanoTime());result.complete(Map.of("observing",true));}catch(RuntimeException error){result.completeExceptionally(error);}});}catch(RuntimeException error){result.completeExceptionally(error);}
        return result;
    }
    private void adminTask(Runnable task){if(!running)throw new RejectedExecutionException("game_owner_stopped");if(!adminTasks.offer(task))throw new RejectedExecutionException("game_admin_queue_full");}
    private void drainAdminTasks(){screenshots.advance();for(int n=0;n<16;n++){Runnable task=adminTasks.poll();if(task==null)break;task.run();}}
    private void syncAdminInventory(UUID id,Inventory.Plan plan){for(Session s:List.copyOf(sessions.values()))if(s.ready&&character(s).equals(id))try{
        // The player can move/use an item while the receipt worker is fsyncing.
        // Never publish an older point delta over a newer acknowledged inventory.
        if(inventories.inventory(id).revision()==plan.after().revision())inventoryChanged(s,plan,()->{});
        else{inventorySnapshot(s,0);refreshReserve(s);}
    }catch(IllegalStateException slow){sessionError(s,"outbound_backpressure",slow);}}
    private void accept(){while(running)try{Socket socket=gateway.accept();try{logins.execute(()->login(socket));}catch(RejectedExecutionException e){socket.close();}}catch(IOException e){if(running)System.err.println("gateway_accept: "+e.getMessage());}}
    // First login packets can follow resource loading and a GC pause on the client.
    // Keep the handshake bounded without dropping healthy cold starts after five seconds.
    private void login(Socket socket){try(socket){socket.setSoTimeout(30000);socket.setTcpNoDelay(true);byte[] frame=Wire.readFrame(socket.getInputStream());ByteBuffer b=ByteBuffer.wrap(frame);if(Wire.varint(b)!=1)throw new IOException("login_id");var in=Wire.input(Arrays.copyOfRange(frame,b.position(),frame.length));UUID protocol=new UUID(in.readLong(),in.readLong());in.readByte();String login=in.readUTF(),name=in.readUTF(),session=in.readUTF(),token=in.readUTF();
        // --login-probe of the Rust client sends an empty token. Mint one for loopback peers;
        // the gateway still checks the session secret and the character owner.
        if(token.isEmpty()&&socket.getInetAddress().isLoopbackAddress())token=accounts.localToken(login,name);
        LocalAccounts.Grant grant=accounts.gateway(protocol,login,name,session,token);socket.getOutputStream().write(Wire.frame(3,new byte[0]));boolean complete=false;for(int i=0;i<16;i++){byte[] request=Wire.readFrame(socket.getInputStream());if(Wire.varint(ByteBuffer.wrap(request))==3){complete=true;break;}}if(!complete)throw new IOException("redirect_request");socket.getOutputStream().write(Wire.frame(10200,Wire.bytes(o->{o.writeUTF(grant.worldHost());o.writeInt(routes.worldPort());o.writeUTF(GamePackets.WORLD_KEY);})));}catch(Exception e){System.err.println("Gateway rejected: "+e.getMessage());}}
    private void run(){
        ownerStarted=System.nanoTime();long deadline=ownerStarted;byte[] buffer=new byte[65535];
        while(running){
            long waitBegin=System.nanoTime(),socketWait=0,receiveWork=0;
            try{var datagram=new DatagramPacket(buffer,buffer.length);udp.receive(datagram);socketWait=System.nanoTime()-waitBegin;long received=System.nanoTime();try{receive((InetSocketAddress)datagram.getSocketAddress(),Arrays.copyOf(buffer,datagram.getLength()));}finally{receiveWork=System.nanoTime()-received;if(receiveWork>=10_000_000L)slowPacket("datagram",datagram.getLength()>4?buffer[4]&255:-1,datagram.getLength(),receiveWork);}}
            catch(SocketTimeoutException ignored){socketWait=System.nanoTime()-waitBegin;}
            catch(Exception e){
                // close() wakes a blocked receive. Keep draining already accepted commands below.
                if(running || !udp.isClosed() || !(e instanceof SocketException)){
                    rejected++;
                    if(rejected<=5)System.err.println("native packet rejected: "+e);
                }
            }
            maxSocketWaitNanos=Math.max(maxSocketWaitNanos,socketWait);maxReceiveNanos=Math.max(maxReceiveNanos,receiveWork);
            drainApplications(deadline);
            if(System.nanoTime()<deadline)flushDueAcks(System.nanoTime());
            long completionBegin=System.nanoTime();inventories.drain();grenadeBridge.drain();advanceGrenades();advanceMines();advanceGrenadeAreas();advanceVitals();advancePlayerStates();advanceQuickSlots();drainAdminTasks();characterDeletions.advance();advanceFpvPlacements();drainCombat();long now=System.nanoTime(),completionWork=now-completionBegin;maxCompletionNanos=Math.max(maxCompletionNanos,completionWork);
            if(now>=deadline){
                long late=now-deadline,gap=lastTickBegin==0?0:now-lastTickBegin;lastTickBegin=now;maxTickLateNanos=Math.max(maxTickLateNanos,late);maxTickGapNanos=Math.max(maxTickGapNanos,gap);
                long begin=now;try{step(now);}catch(Exception e){System.err.println("native tick failed: "+e);e.printStackTrace();running=false;}long work=System.nanoTime()-begin;maxTickNanos=Math.max(maxTickNanos,work);
                deadline+=50_000_000;if(now>=deadline){long missed=(now-deadline)/50_000_000+1;skipped+=missed;deadline+=missed*50_000_000;
                    if(lateTicks.size()==8)lateTicks.removeFirst();lateTicks.addLast(Map.of("tick",tick,"uptimeMs",(now-ownerStarted)/1e6,"lateMs",late/1e6,"gapMs",gap/1e6,"socketWaitMs",socketWait/1e6,"receiveMs",receiveWork/1e6,"completionMs",completionWork/1e6,"tickMs",work/1e6,"missedSlots",missed));
                }
            }
        }
    }
    private void sendRaw(Session s,byte[] bytes)throws IOException{udp.send(new DatagramPacket(bytes,bytes.length,s.address));}
    private void enqueueOrRetire(Session s,byte[] stream){enqueueOrRetire(s,0,stream);}
    private void enqueueOrRetire(Session s,int lane,byte[] stream){if(sessions.get(s.address)!=s)return;try{enqueue(s,lane,stream);}catch(IllegalStateException slow){sessionError(s,"outbound_backpressure",slow);}}
    private void enqueue(Session s,int lane,byte[] stream){
        if(s.disconnecting)return;
        if(s.rust){stream=s.dialect.outgoing(stream,s.rustPeer);if(stream.length==0)return;}
        if(s.vehicleCapable)stream=VehicleEnvelope.current(stream);
        s.lanes[lane].queued.append(stream);
    }
    private ByteBuffer reliablePacket(Session session,int lane){
        return ByteBuffer.allocate(UDP_BYTES).putInt(session.id).put((byte)lane);
    }
    private void sendReliablePacket(Session session,ByteBuffer packet,boolean data,int acks)throws IOException{
        udp.send(new DatagramPacket(packet.array(),packet.position(),session.address));
        reliableUdpDatagrams++;reliableUdpBytes+=packet.position();acknowledgedSegments+=acks;
        if(acks>0){if(data)mixedAckDatagrams++;else ackOnlyDatagrams++;}
    }
    private void sendAcks(Session session,int lane)throws IOException{
        Lane output=session.lanes[lane];
        while(!output.acks.isEmpty()){
            ByteBuffer packet=reliablePacket(session,lane);
            int acks=output.acks.writeTo(packet,WINDOW,output.rx);
            sendReliablePacket(session,packet,false,acks);
        }
    }
    private void flushDueAcks(long now){
        for(var it=ackPending.iterator();it.hasNext();){
            Session session=it.next();
            if(sessions.get(session.address)!=session){it.remove();continue;}
            try{
                for(int lane=0;lane<2;lane++)if(session.lanes[lane].acks.due(now))sendAcks(session,lane);
            }catch(IOException failure){sessionError(session,"transport_ack_failed",failure);}
            if(sessions.get(session.address)!=session||(session.lanes[0].acks.isEmpty()&&session.lanes[1].acks.isEmpty()))it.remove();
        }
    }
    private void acknowledge(Session s,int lane,int sequence,int timestamp,long now)throws IOException{
        ReliableAcks acks=s.lanes[lane].acks;
        acks.add(sequence,timestamp,now);
        ackPending.add(s);
        if(acks.size()>=WINDOW)sendAcks(s,lane);
    }
    private void sendReliableData(Session session,int lane,ByteBuffer packet,int kind,int sequence,int time,byte[] payload)throws IOException{
        if(packet.remaining()<20+payload.length){
            finishReliableData(session,lane,packet);
            packet.clear().putInt(session.id).put((byte)lane);
        }
        packet.put((byte)kind).put((byte)0).putShort((short)WINDOW)
            .putInt(time).putInt(sequence).putInt(session.lanes[lane].rx).putInt(payload.length).put(payload);
    }
    private void finishReliableData(Session session,int lane,ByteBuffer packet)throws IOException{
        if(packet.position()==5)return;
        Lane output=session.lanes[lane];
        int acks=output.acks.writeTo(packet,WINDOW,output.rx);
        sendReliablePacket(session,packet,true,acks);
    }
    private void flush(Session s,long now)throws IOException{
        for(int lane=0;lane<2;lane++){
            Lane outgoing=s.lanes[lane];
            boolean mapLane=lane==1&&s.ready;
            int budget=mapLane?s.chunkSend.budget(tick,sessions.size()):16;
            ByteBuffer packet=null;
            for(var entry:outgoing.sent.entrySet()){
                if(budget==0)break;
                Sent sent=entry.getValue();
                long sinceSent=now-sent.last;
                boolean timedOut=sinceSent>=s.retryTiming.timeout(sent.attempts);
                boolean gap=mapLane&&sent.attempts==1&&s.chunkSend.likelyGap(entry.getKey())&&sinceSent>=s.retryTiming.gapDelay();
                if(!timedOut&&!gap)continue;
                if(ReliableRetryTiming.stalled(s.ready,s.address.getAddress().isLoopbackAddress(),now-sent.first,sent.attempts)&&!s.localReceiverStillBound(now)){
                    long lastAckMs=outgoing.lastAck==0?-1:(now-outgoing.lastAck)/1_000_000;
                    throw new IOException("reliable_stalled lane="+lane+" seq="+Integer.toUnsignedString(entry.getKey())
                            +" ageMs="+(now-sent.first)/1_000_000+" attempts="+sent.attempts+" lastAckMs="+lastAckMs
                            +" unacked="+outgoing.sent.size()+" queued="+outgoing.queued.size()
                            +" rtoMs="+s.retryTiming.timeout(1)/1_000_000);
                }
                if(packet==null)packet=reliablePacket(s,lane);
                sendReliableData(s,lane,packet,129,entry.getKey(),(int)(now/1_000_000),sent.payload);
                entry.setValue(new Sent(sent.payload,sent.first,now,sent.attempts+1));
                retries++;
                if(mapLane){
                    s.chunkSend.loss(now,s.retryTiming.timeout(1));
                    s.chunkSend.sent();
                    if(!timedOut)chunkGapRetries++;
                }
                budget=Math.min(budget-1,15);
            }
            while(budget-->0&&!outgoing.queued.isEmpty()
                &&(mapLane?s.chunkSend.allows(outgoing.tx,outgoing.sent.size()):outgoing.sent.size()<WINDOW)){
                byte[] payload=outgoing.queued.remove();
                int seq=outgoing.tx++;
                if(packet==null)packet=reliablePacket(s,lane);
                sendReliableData(s,lane,packet,1,seq,(int)(now/1_000_000),payload);
                outboundReliableDatagrams++;
                outgoing.sent.put(seq,new Sent(payload,now,now,1));
                if(mapLane){
                    s.chunkSend.sent();
                    chunkPayloadBytes+=payload.length;
                    chunkPeakInFlight=Math.max(chunkPeakInFlight,outgoing.sent.size());
                }
            }
            if(packet!=null)finishReliableData(s,lane,packet);
            if(outgoing.acks.due(now))sendAcks(s,lane);
        }
    }
    private static void observeAck(Session session,Lane lane,Sent packet,long now){
        if(packet==null)return;
        lane.lastAck=now;
        // A retransmitted packet's ACK cannot identify which send arrived.
        if(packet.attempts==1)session.retryTiming.observe(now-packet.last);
    }
    private void receive(InetSocketAddress address,byte[] raw)throws Exception{if(speak!=null&&szserver.voice.SpeakHost.owns(raw)){speak.receive(address,raw);return;}if(raw.length<5)throw new IOException("datagram_header");ByteBuffer b=ByteBuffer.wrap(raw);int connection=b.getInt(),type=b.get()&255;datagrams.merge(type,1L,Long::sum);Session s=sessions.get(address);
        if(type==20){if(raw.length<6||raw.length>512||b.get()!=1)throw new IOException("hello_version");if(s!=null&&s.clientId==connection){if(!s.accepted)challenge(s);return;}if(s!=null)remove(s,"udp_address_reused");if(sessions.size()>=MAX_SESSIONS)return;long began=System.nanoTime();byte[] cookie=new byte[20];random.nextBytes(cookie);int id=random.nextInt();long cookieEnd=System.nanoTime();s=new Session(address,id,connection,cookie,chunkSettings);sessions.put(address,s);long sessionEnd=System.nanoTime();challenge(s);long challengeEnd=System.nanoTime();maxHelloCookieNanos=Math.max(maxHelloCookieNanos,cookieEnd-began);maxHelloSessionNanos=Math.max(maxHelloSessionNanos,sessionEnd-cookieEnd);maxHelloChallengeNanos=Math.max(maxHelloChallengeNanos,challengeEnd-sessionEnd);return;}
        if(s==null||s.id!=connection){connectionMismatch++;return;}s.last=System.nanoTime();
        if(type==17){if(b.remaining()!=25||b.get()!=20)throw new IOException("cookie_size");byte[] cookie=new byte[20];b.get(cookie);int nonce=b.getInt();if(!java.security.MessageDigest.isEqual(cookie,s.cookie))throw new IOException("cookie_invalid");if(!s.accepted)s.retryTiming.observe(System.nanoTime()-s.challengeStarted);s.accepted=true;Session target=s;sendRaw(s,Wire.bytes(o->{o.writeInt(target.id);o.writeByte(18);o.writeInt(nonce+1);o.writeInt(0);}));return;}
        if(!s.accepted)return;if(type==16){remove(s,"client_close");return;}if(type==22||type==23)return;if(type!=0&&type!=1)return;Lane l=s.lanes[type];
        while(b.hasRemaining()){if(b.remaining()<20)throw new IOException("reliable_header");int kind=b.get()&7;b.get();int peerWindow=Short.toUnsignedInt(b.getShort());int time=b.getInt(),seq=b.getInt(),peerRx=b.getInt(),value=b.getInt();
            long now=System.nanoTime();
            if(type==1)s.chunkSend.peer(peerRx,peerWindow,l.tx);
            var pending=l.sent.entrySet().iterator();
            Sent cumulativeSample=null;
            boolean cumulativeProgress=false;
            while(l.tx-peerRx>=0&&pending.hasNext()){
                var entry=pending.next();
                int age=peerRx-entry.getKey();
                if(age<=0||age>=4096)break;
                if(entry.getValue().attempts==1)cumulativeSample=entry.getValue();
                if(type==1)s.chunkSend.acknowledge(entry.getKey());
                pending.remove();
                cumulativeProgress=true;
            }
            if(cumulativeProgress)l.lastAck=now;
            observeAck(s,l,cumulativeSample,now);
            if(kind==2){if(value<0||value>(type==1?ChunkSendWindow.MAX_WINDOW:WINDOW))throw new IOException("ack_range");for(int i=0;i<value;i++){int acknowledged=seq+i;Sent packet=l.sent.remove(acknowledged);if(type==1&&packet!=null)s.chunkSend.acknowledge(acknowledged);observeAck(s,l,packet,now);}continue;}
            if(kind!=1||value<0||value>b.remaining()||value>8192)throw new IOException("reliable_data");byte[] payload=new byte[value];b.get(payload);
            int distance=seq-l.rx;if(Integer.compareUnsigned(distance,WINDOW)>=0){if(distance<0)acknowledge(s,type,seq,time,now);continue;}
            l.received.putIfAbsent(seq,payload);acknowledge(s,type,seq,time,now);while(l.received.containsKey(l.rx)){byte[] part=l.received.remove(l.rx++);l.stream.append(part);if(!l.parsing){l.parsing=true;parseReady.addLast(new ParseTarget(s,type));}}
        }
    }
    private static byte[] challengeBytes(Session s){return Wire.bytes(o->{o.writeInt(s.clientId);o.writeByte(21);o.writeByte(0);o.writeByte(1);o.writeInt(s.id);o.writeByte(20);o.write(s.cookie);});}
    private void challenge(Session s)throws IOException{sendRaw(s,challengeBytes(s));}
    private void slowPacket(String phase,int id,int bytes,long nanos){
        if(slowPackets.size()==8)slowPackets.removeFirst();slowPackets.addLast(Map.of("phase",phase,"id",id,"bytes",bytes,"ms",nanos/1e6,"uptimeMs",(System.nanoTime()-ownerStarted)/1e6));
    }
    private void drainApplications(long tickDeadline){
        // One message per lane turn: a busy client cannot monopolize accumulated frames.
        // This budget cannot preempt a single handler; slow-handler records expose that case.
        long until=Math.min(tickDeadline,System.nanoTime()+2_000_000L);int budget=64;
        while(!parseReady.isEmpty()&&budget-->0&&System.nanoTime()<until){
            ParseTarget target=parseReady.removeFirst();Session s=target.session();Lane lane=s.lanes[target.lane()];
            if(sessions.get(s.address)!=s){lane.parsing=false;continue;}
            ReliableInput.Message message;
            try{message=lane.stream.next();}catch(IOException error){lane.parsing=false;rejected++;sessionError(s,"invalid_reliable_stream",error);continue;}
            if(message==null){lane.parsing=false;continue;}
            long begin=System.nanoTime();
            try{application(s,message.id(),message.body());}catch(Exception error){rejected++;if(rejected<10)System.err.println("message "+message.id()+" rejected: "+error);}
            finally{long work=System.nanoTime()-begin;maxApplicationNanos=Math.max(maxApplicationNanos,work);if(work>=10_000_000L)slowPacket("application",message.id(),message.body().length,work);}
            if(sessions.get(s.address)==s)parseReady.addLast(target);else lane.parsing=false;
        }
        if(!parseReady.isEmpty())applicationBudgetYields++;
    }
    private void voiceRequest(Session session,szserver.voice.VoicePackets.Request request) {
        if(voiceTokens==null||session.voiceReply!=null)return;
        long now=System.nanoTime();
        if(session.lastVoiceRequest!=null&&session.lastVoiceRequest.action()==request.action()&&now-session.nextVoiceRequest<0)return;
        session.lastVoiceRequest=request;
        session.nextVoiceRequest=now+200_000_000L;
        session.voiceReply=voiceTokens.request(request,session.grant.name()).exceptionally(failure->null);
    }

    private final szserver.voice.SpeakHost speak=Boolean.parseBoolean(System.getProperty("szserver.voice","true"))?new szserver.voice.SpeakHost(this::sendVoice):null;
    private void sendVoice(byte[] data,InetSocketAddress to)throws IOException{udp.send(new DatagramPacket(data,data.length,to));}
    private boolean hasNearVoice(Session s){return s.rust?speak!=null:voiceTokens!=null;}
    /** The client asks by itself when it enters a party or a location with voice; it gets a seat in the room and speaks to the world's UDP port. */
    private void speakJoin(Session s,byte[] body)throws IOException{
        var join=RustVoice.join(body);if(join==null||s.speakReply!=null)return;Long party=squads.id(s.incarnation);
        String room=speak==null?null:switch(join.channel()){case RustVoice.NEAR->"near";case RustVoice.PARTY->party==null?null:"party-"+party;case RustVoice.ECHO->"echo-"+s.incarnation;default->null;};
        s.voiceRequest=join;s.voiceRoom=room;
        if(room==null){s.speakReply=CompletableFuture.completedFuture(null);return;}
        String host=s.grant.worldHost();
        try{s.speakReply=CompletableFuture.supplyAsync(()->{
            try{return ConnectionRoutes.endpoint(InetAddress.getByName(host).getHostAddress(),routes.worldPort());}
            catch(IOException unknown){return null;}
        },logins);}catch(RejectedExecutionException busy){s.speakReply=CompletableFuture.completedFuture(null);}
    }
    private void advanceSpeak(Session s){
        if(speak==null||!s.rust)return;
        if(s.speakReply!=null&&s.speakReply.isDone()){
            // Only DNS runs asynchronously. Create the seat in the same tick as the membership check.
            String address=s.speakReply.exceptionally(failed->null).join(),room=s.voiceRoom;
            var join=s.voiceRequest;s.speakReply=null;s.voiceRequest=null;s.voiceRoom=null;
            boolean ok=address!=null&&RustVoice.current(join,room,squads.id(s.incarnation));
            byte[] reply=ok?RustVoice.reply(join,room,address,speak.join(character(s),s.grant.name(),room,
                join.channel()==RustVoice.NEAR?RustVoice.RANGE:0,join.channel()==RustVoice.ECHO)):RustVoice.reply(join,null,null,null);
            s.lanes[0].queued.append(s.dialect.voiceReply(reply));
        }
        speak.place(character(s),s.pos[0],s.pos[1],s.pos[2]);
        if(tick-s.nearVoiceSent<60)return;s.nearVoiceSent=tick; // again and again: the others may have come into view since
        for(Session other:sessions.values())if(other!=s&&other.ready&&other.rust&&(other.nearVoice||s.nearVoiceSeen.contains(other.entity))){
            enqueue(s,0,GamePackets.attributes(tick,other.entity,Map.of(RustVoice.NEAR_ATTRIBUTE,new byte[]{(byte)(other.nearVoice?1:0)})));if(other.nearVoice)s.nearVoiceSeen.add(other.entity);else s.nearVoiceSeen.remove(other.entity);}
    }
    private void advanceVoice(Session session) {
        advanceSpeak(session);
        if(session.voiceReply==null||!session.voiceReply.isDone())return;
        var pending=session.voiceReply;
        session.voiceReply=null;
        byte[] reply=pending.getNow(null);
        if(reply!=null)enqueue(session,0,reply);
    }

    private final List<RustDialect> rustDialects=RustDialect.loadAll();
    private void application(Session s,int id,byte[] body)throws Exception{
        if(s.rust){var translated=s.dialect.incoming(id,body,s.rustPeer);if(translated==null)return;
            if(translated.reply()!=null){s.lanes[0].queued.append(translated.reply());return;} // already in this client's layout
            id=translated.id();body=translated.body();
            if(loot!=null&&s.ready&&!s.knock.down()&&loot.packet(s,id,body))return; // must run before the window-close handling
            if(signals!=null&&s.ready&&!s.knock.down()&&signals.packet(s,id,body))return;
            // PacketSwitchItem {i32 index; bool}: weapon choice.
            if(id==1719){if(body.length==5){int index=ByteBuffer.wrap(body).getInt();int[] hands={HandPackets.PRIMARY,HandPackets.SECONDARY,HandPackets.MELEE,HandPackets.GRENADE,HandPackets.BOLT};if(s.ready&&administrator(s)){if(index>=0&&index<AdminMenu.HOTBAR){s.creativeSelected=index;s.adminSelected=null;adminMenu.changed(character(s),s.grant.name());}}else if(index>=0&&index<hands.length&&s.ready)selectHand(s,new HandPackets.Selection(hands[index],false));}return;}
            if(id==RustVoice.JOIN_REQUEST){if(s.ready)speakJoin(s,body);return;}
            if(id==OWN_ATTRIBUTE){ownAttribute(s,body);return;}
            // PacketInventoryClose {i16 window; i16 -1}, sent instead of 1570.
            if(id==1857){if(s.ready&&body.length==4){int window=ByteBuffer.wrap(body).getShort();if(window==41)vendorCartReturn(s);else if(s.service!=null&&window==s.service.id)serviceReturn(s);}return;}
            // Developer mode switch {bool}, mapped to the ADMIN game mode.
            if(id==665){if(s.ready&&body.length==1)changeMode(s,ByteBuffer.allocate(4).putInt(body[0]!=0?PlayerRules.Mode.ADMIN.ordinal():PlayerRules.Mode.STALKER.ordinal()).array());return;}
            // PacketCFNanoTimeRequest {i64} -> 856 {echo, server nanoseconds}. The client repeats it until answered.
            if(id==815){long asked=Wire.input(body).readLong();enqueue(s,0,Wire.dynamic("1470243744",Wire.bytes(o->{o.writeLong(asked);o.writeLong(System.nanoTime());})));return;}
        }
        // Base screen request {UTF settlement id}.
        if(id==BaseScreens.REQUEST){
            if(!s.ready||body.length<2||body.length>66||living==null)return;String base=Wire.input(body).readUTF();
            byte[] screen=baseScreens.screen(base,serviceSpots(),s.pos,this::hasBarters,reputation.base(base),reputation.points(character(s),base));if(screen!=null)enqueue(s,0,Wire.dynamic(BarterTreePackets.SETTLEMENT_CLASS,screen));return;
        }
        // PacketCFLogHandbookEntityOpen {UTF id; u8 absent; [i32 source]}.
        if(id==1298){if(s.ready)handbookOpen(s,body);return;}
        if(s.ready&&NpcEditorHooks.application(this,s,id,body))return;
        if(applicationCounts.containsKey(id)||applicationCounts.size()<512)applicationCounts.merge(id,1L,Long::sum);
        if(id==7){enqueue(s,0,Wire.frame(10,new byte[0]));return;}
        if(id==8){if(s.grant!=null||s.authentication!=null)return;var in=Wire.input(body);UUID protocol=new UUID(in.readLong(),in.readLong());String ticket=in.readUTF();in.readInt();if(in.available()!=0)throw new IOException("login_body");
            s.loginProtocol=protocol;s.dialect=rustDialects.stream().filter(d->d.matches(protocol)).findFirst().orElse(null);s.rust=s.dialect!=null;s.authenticationOrder=Math.incrementExact(authenticationOrder);authenticationOrder=s.authenticationOrder;CompletableFuture<LocalAccounts.Grant> pending=new CompletableFuture<>();s.authentication=pending;
            try{logins.execute(()->{try{pending.complete(accounts.claim(protocol,ticket));}catch(Exception error){pending.completeExceptionally(error);}});}catch(RejectedExecutionException full){pending.completeExceptionally(full);}return;
        }
        if(!s.ready)return;
        if(id==1501)id=5; // Current native dynamic envelope (legacy peers use 5).
        if(id==5){
            var dynamic=Wire.input(body);String name=dynamic.readUTF();
            if(szserver.voice.VoicePackets.REQUEST_CLASS.equals(name)){
                var voice=szserver.voice.VoicePackets.read(dynamic.readAllBytes(),false);
                if(voice!=null)voiceRequest(s,voice);return;
            }
            if(szserver.voice.VoicePackets.WORLD_RPC_CLASS.equals(name)){
                var voice=szserver.voice.VoicePackets.read(dynamic.readAllBytes(),true);
                if(voice!=null){voiceRequest(s,voice);return;}
            }
            int registered=GameplayPacketAliases.registered(name);if(registered!=0){id=registered;body=dynamic.readAllBytes();}
        }
        if(id==OWN_ATTRIBUTE){ownAttribute(s,body);return;}
        if(id==szserver.voice.VoicePackets.REQUEST_ID||id==szserver.voice.VoicePackets.WORLD_RPC_ID){
            var voice=szserver.voice.VoicePackets.read(body,id==szserver.voice.VoicePackets.WORLD_RPC_ID);
            if(voice!=null){voiceRequest(s,voice);return;}
        }
        if(id==ScreenshotPackets.RESPONSE){screenshots.receive(s.incarnation,body);return;}
        if(id==GameplayPacketAliases.STREAM_FIRE){
            if(body.length!=0)throw new IOException("stream_fire_request_size");
            fireStream(s);return;
        }
        if(id==ScreenshotPackets.ENVELOPE){byte[] capture=ScreenshotPackets.envelope(body);if(capture!=null){screenshots.receive(s.incarnation,capture);return;}
            MailPackets.Inner inner;try{inner=MailPackets.unwrap(body);}catch(IOException|RuntimeException other){return;}
            if(s.ready&&(inner.id()==Traders.RPC||MailPackets.RUST_WRAPPED.containsValue(inner.id())))application(s,inner.id(),inner.body());return;}
        if(s.knock.down()&&Knockdown.refused(id))return;
        if(id==1070){grenadeStart(s,GrenadePackets.start(body));return;}
        if(id==973){grenadeThrow(s,GrenadePackets.read(body));return;}
        if(id==NativeAdminPackets.GIVE_ID){nativeGive(s,NativeAdminPackets.give(body));return;}
        if(id==NativeAdminPackets.AMMO_ID){nativeAmmo(s,body);return;}
        if(id==NativeAdminPackets.ADDRESS_ID){s.adminSelected=NativeAdminPackets.address(body);return;}
        if(id==NativeAdminPackets.ECHO_ID){nativeEcho(s,body);return;}
        if(id==1719){s.creativeSelected=NativeAdminPackets.selected(body);s.adminSelected=null;return;}
        if(id==1033){anomalyVelocityEcho(body);return;}
        if(id==1338){anomalyForceEcho(body);return;}
        if(id==747){anomalyStrengthSave(s,body);return;}
        if(id==559){anomalyConfigurationSave(s,body);return;}
        if(szserver.client.AlliancePackets.request(id)){changeFaction(s,szserver.client.AlliancePackets.faction(body));return;}
        if(Knockdown.request(id)){knockRequest(s,id,body);return;}
        if(s.knock.down()&&Knockdown.refused(id))return;
        if(loot!=null&&s.ready&&!s.knock.down()&&loot.packet(s,id,body))return;
        if(signals!=null&&s.ready&&!s.knock.down()&&signals.packet(s,id,body))return;
        if(s.vendor!=null)traceVendor(s,id,body);
        if(id==Traders.OPEN_USE){useEntities(s,body);return;}
        if(id==Traders.RPC&&(mailRequest(s,body)||friendsRequest(s,body)||s.ready&&newYearTree!=null&&newYearTree.account(s,body)))return;
        if(friendPacket(s,id,body))return;
        if(id==Traders.RPC){byte[] reply=Traders.rpc(body,s.grant.name());if(reply==null&&(reply=RustRpc.kitEmptyReply(true,body))!=null)reply=Wire.dynamic(MailPackets.CB_REPLY,reply);if(reply!=null)enqueue(s,0,reply);return;}
        if(id==Traders.BUY){vendorBuy(s,Traders.purchase(body));return;}
        if(id==Traders.SELL){vendorSell(s,Traders.ticket(body));return;}
        if(s.vendor!=null){Integer owner=VendorCart.owner(id,body);if(owner!=null&&owner==Traders.WINDOW){vendorMove(s,id,body);return;}} // sell cart moves
        if(s.barter!=null){Integer owner=VendorCart.owner(id,body);if(owner!=null&&owner==Traders.BARTER_WINDOW){barterMove(s,id,body);return;}}
        if(s.service!=null){Integer owner=VendorCart.owner(id,body);if(owner!=null&&owner==s.service.id){serviceMove(s,id,body);return;}}
        if(servicePacket(s,id,body)||postPacket(s,id,body))return;
        if(id==VendorCart.EMPTIED||id==Traders.RESET||id==VendorCart.SCREEN_CLOSED){vendorCartReturn(s);barterCartReturn(s);serviceReturn(s);return;}
        if(id==Traders.RESET){return;}
        if(id==DialogPackets.OPTION_ID){dialogOption(s,body);return;}
        if(id==BARTER_OPEN_ID){int[] r=Traders.barterRequest(body);barterOpen(s,r[0],r[1]);return;}
        if(id==BARTER_EXCHANGE_ID){barterExchange(s,Traders.barterExchange(body));return;}
        if(id==BARTER_AFTER_ID||id==BARTER_RECIPE_ID)return;
        if(id==BarterTreePackets.GO_ID){barterGo(s,BarterTreePackets.readGo(body));return;}
        if(id==BarterTreePackets.TRACK_ID){enqueue(s,0,GamePackets.chat("Отслеживание рецептов пока не работает."));return;}
        if(id==BARTER_BACK_ID){barterBack(s);return;} // ESC in a barter window opened without a tree
        if(id==QuestPackets.TRACK_ID){questTrack(s,QuestPackets.readTrack(body));return;}
        if(id==QuestPackets.JOURNAL_ID){questJournal(s,QuestPackets.readJournalRequest(body));return;}
        if(id==QuestPackets.COMPLETE_ID||id==QuestPackets.FAIL_ID){questAdmin(s,id==QuestPackets.COMPLETE_ID,QuestPackets.readInt(body));return;}
        if(id==DialogPackets.CLOSED_ID||id==DialogPackets.STEP_ID){if(id==DialogPackets.CLOSED_ID&&System.currentTimeMillis()-s.dialogReplacedAt>1500){s.dialogId=0;s.dialogBot=null;}return;}
        if(id==1297){
            var in=Wire.input(body);int sequence=in.readInt();if(in.available()!=0)throw new IOException("invalid_offer_subscription");
            enqueueOrRetire(s,ProfileCatalog.subscription(sequence));return;
        }
        if(newYearTree!=null&&s.ready&&newYearTree.packet(s,id,body))return;
        if(id==466){sceneConfiguration(s,body);return;}
        if(id==1191||id==1610){sceneConfigurationSave(s,body,id==1610);return;}
        String sceneKind=szserver.client.SceneEditPackets.kind(id);if(sceneKind!=null){sceneEdit(s,sceneKind,body);return;}
        if(id==szserver.client.PortalPackets.STATUS_ID){portalStatus(s,szserver.client.PortalPackets.status(body));return;}
        if(id==ContractPackets.REQUEST||id==ContractPackets.ACCEPT||id==ContractPackets.REJECT||id==ContractPackets.DROP){boardAnswer(s,id,body);return;}
        if(id==szserver.client.PortalPackets.INTERACT_ID){UUID selected=szserver.client.PortalPackets.interaction(body);if(boardUse(s,selected)||chargerUse(s,selected))return;s.portalUse=selected;s.portalUseUntil=System.nanoTime()+1_000_000_000L;requestPortal(s,selected);sceneInteraction(s,selected);return;}
        if(id==1481){nativeBlockIntents++;szserver.client.PortalPackets.emptyHand(body);return;}
        if(id==167){NativeBlockPackets.target(body,false);nativeBlockIntents++;return;}
        if(id==2013){nativeDestroy(s,body);return;}
        if(szserver.client.TeleportPackets.mapId(id,body.length)){try{teleport(s,TeleportCommands.map(body),"Телепортация по карте выполнена.");}catch(IllegalArgumentException error){enqueue(s,0,GamePackets.chat(error.getMessage()));}return;}
        if(id==1022){meleeSwing(s,body);return;}
        if(id==1435){meleeHit(s,body);return;}
        if(id==SuicideCommand.PACKET_ID){if(body.length!=0)throw new IOException("suicide_request_size");suicide(s);return;}
        if(id==WorldItemPackets.DROP_ID){dropItem(s,WorldItemPackets.drop(body));return;}
        if(id==WorldItemPackets.PICKUP_ID){int target=WorldItemPackets.pickup(body);if(talkTrader(s,target))return;pickupItem(s,target);return;}
        if(id==1114){npcAvailability(s,body);return;}
        if(id==InventoryPackets.DELETE_ID){inventoryDelete(s,body);return;}
        if(id==1842){var request=inventories.quickBindRequest(body);if(request.owner()!=0||request.source()!=null&&(request.source().aggregate()>1||!StorageLayout.validAddress(request.source())))throw new IOException("quick_binding_owner_or_address");queueQuick(s,new QuickIntent(request,null,request.source()==null?null:inventory(s).at(request.source())));return;}
        if(id==1628){queueQuick(s,new QuickIntent(null,inventories.quickUseRequest(body),null));return;}
        if(id==693){var use=inventories.medicineRequest(body,s.inventoryScreen.page());int owner=use.owner(),sequence=use.sequence();Inventory.Address address=use.address();Runnable ack=()->enqueue(s,0,InventoryPackets.ack(owner,sequence));
            if(address!=null&&!validInventoryTransfer(s,new InventoryTransfer(id,new InventoryPackets.Request(owner,sequence,address,List.of(),0,false,-1),s.inventoryScreen.page()))||address==null&&owner!=0){inventorySnapshot(s,owner);ack.run();return;}
            useInventoryItem(s,address,ack);return;}

        if(id==1741){var in=Wire.input(body);Inventory.Address address=new Inventory.Address(in.readUnsignedByte(),in.readUnsignedByte(),in.readUnsignedShort());int owner=in.readShort(),sequence=in.readShort();if(owner!=0||address.aggregate()!=1||in.available()!=0)throw new IOException("lootbox_open_all_request");ItemStack selected=inventory(s).at(address);if(selected==null||!inventories.lootboxes().isBox(selected.id())){enqueue(s,0,InventoryPackets.ack(owner,sequence));return;}int count=Math.min(500,LootboxOpening.count(inventory(s),selected.id()));if(s.hp<=0||s.respawning){enqueue(s,0,InventoryPackets.ack(owner,sequence));return;}inventories.openLootboxes(character(s),selected.id(),count,result->{inventoryChanged(s,result.plan(),()->enqueue(s,0,InventoryPackets.ack(owner,sequence)));enqueue(s,0,GamePackets.chat("Открыто ящиков: "+count+". Добыча добавлена в рюкзак."));},error->{inventorySnapshot(s,0);enqueue(s,0,InventoryPackets.ack(owner,sequence));enqueue(s,0,GamePackets.chat(lootboxError(error)));});return;}
        if(id==695){if(body.length!=16)throw new IOException("lootbox_finish_request");var in=Wire.input(body);if(s.openedCase!=null&&s.openedCase.receipt.equals(new UUID(in.readLong(),in.readLong())))s.openedCase=null;return;}
        if(id==928){if(body.length!=4||ByteBuffer.wrap(body).getInt()!=-1)throw new IOException("inventory_open");openInventory(s);return;}
        if(id==MailPackets.OPEN_TRASH_REQUEST){if(body.length!=0)throw new IOException("trash_open");openTrash(s);return;}
        if(id==562){if(body.length!=4)throw new IOException("storage_open");int page=ByteBuffer.wrap(body).getInt();if(page<0||page>=InventoryScreen.PAGES)throw new IOException("storage_page");openStorage(s,page,false);return;}
        if(id==InventoryPackets.SORT_ID){inventorySort(s,body);return;}
        if(id==VendorCart.PLATE){plateRequest(s,body);return;}
        if(id==1231||id==102||id==1627||id==2009){inventoryRequest(s,id,body);return;}
        if(id==212){if(!playerRules.entitled(character(s))){inventorySnapshot(s,0);if(body.length>=4&&ByteBuffer.wrap(body).getShort()==0)enqueue(s,0,InventoryPackets.ack(0,ByteBuffer.wrap(body).getShort(2)));enqueue(s,0,GamePackets.chat("item_editor_requires_admin"));return;}if(body.length<18||body.length>8200)throw new IOException("editor_request_size");var in=Wire.input(body);int owner=in.readShort(),sequence=in.readShort();Inventory.Address address=new Inventory.Address(in.readUnsignedByte(),in.readUnsignedByte(),in.readUnsignedShort());if(owner!=0||address.aggregate()==2)throw new IOException("editor_owner");inventories.edit(character(s),address,in.readAllBytes(),plan->inventoryChanged(s,plan,()->enqueue(s,0,InventoryPackets.ack(owner,sequence))),error->{inventorySnapshot(s,0);enqueue(s,0,InventoryPackets.ack(owner,sequence));enqueue(s,0,GamePackets.chat(error));});return;}
        if(id==1527){if(!playerRules.entitled(character(s))){inventorySnapshot(s,0);enqueue(s,0,GamePackets.chat("item_editor_requires_admin"));return;}if(body.length<10||body.length>65536||body[0]!=1)throw new IOException("editor_config_size");var in=Wire.input(body);in.readByte();Inventory.Address address=new Inventory.Address(in.readUnsignedByte(),in.readUnsignedByte(),in.readUnsignedShort());int size=in.readInt();if(address.aggregate()==2||size<=0||size!=in.available())throw new IOException("editor_config_layout");inventories.edit(character(s),address,in.readAllBytes(),true,plan->inventoryChanged(s,plan,()->{}),error->{inventorySnapshot(s,0);enqueue(s,0,GamePackets.chat(error));});return;}
        if(id==366||id==598){var in=Wire.input(body);int owner,sequence,slot=0,selection=0;Inventory.Address target,source;
            if(id==366){slot=in.readInt();target=nullableAddress(in);int absent=in.readUnsignedByte();if(absent>1)throw new IOException("paint_source_presence");source=absent==1?null:nullableAddress(in);selection=in.readInt();owner=in.readShort();sequence=in.readShort();}
            else{owner=in.readShort();sequence=in.readShort();target=nullableAddress(in);source=nullableAddress(in);}
            if(selection< -1||slot<0||slot>1||in.available()!=0)throw new IOException("cosmetic_request");
            target=InventoryPackets.normalizeAddress(target,owner,s.inventoryScreen.page());
            source=InventoryPackets.normalizeAddress(source,owner,s.inventoryScreen.page());
            if(!itemActionVisible(s,owner,target,source)){rejectItemAction(s,owner,sequence);return;}
            if(id==366&&source==null&&selection>0&&!playerRules.entitled(character(s))){inventorySnapshot(s,0);enqueue(s,0,InventoryPackets.ack(owner,sequence));enqueue(s,0,GamePackets.chat("paint_editor_requires_admin"));return;}
            inventories.cosmetic(character(s),target,source,selection,slot,id==598,plan->inventoryChanged(s,plan,()->enqueue(s,0,InventoryPackets.ack(owner,sequence))),error->{inventorySnapshot(s,owner);enqueue(s,0,InventoryPackets.ack(owner,sequence));enqueue(s,0,GamePackets.chat(error));});return;}
        if(id==UnderbarrelPackets.UNLOAD_ID){unloadLauncher(s,UnderbarrelPackets.unload(body));return;}
        if(id==InventoryPackets.WEAPON_UNLOAD_ID){unloadWeapon(s,InventoryPackets.weaponUnload(body,s.inventoryScreen.page()));return;}
        if(id==GameplayPacketAliases.WEAPON_MODULE){
            var request=inventories.weaponModuleRequest(body);
            Inventory.Address target=request.target(),source=request.source();
            if(target==null||target.aggregate()>1||!StorageLayout.validAddress(target)
                    ||source!=null&&(source.aggregate()>1||!StorageLayout.validAddress(source)))throw new IOException("weapon_module_inventory_address");
            if(!InventoryScreen.available(s.hp,s.respawning)){inventorySnapshot(s,0);return;}
            inventories.weaponModule(character(s),target,source,plan->inventoryChanged(s,plan,()->{}),error->{
                inventorySnapshot(s,0);enqueue(s,0,GamePackets.chat(error));
            });
            return;
        }
        if(id==1449){var in=Wire.input(body);int owner=in.readShort(),sequence=in.readShort();Inventory.Address target=nullableAddress(in),source=nullableAddress(in);int selection=in.readInt(),slot=in.readUnsignedByte();if(selection<0||slot>=18||in.available()!=0)throw new IOException("module_request");
            target=InventoryPackets.normalizeAddress(target,owner,s.inventoryScreen.page());
            source=InventoryPackets.normalizeAddress(source,owner,s.inventoryScreen.page());
            if(!itemActionVisible(s,owner,target,source)){rejectItemAction(s,owner,sequence);return;}
            inventories.module(character(s),target,source,selection,slot,plan->inventoryChanged(s,plan,()->enqueue(s,0,InventoryPackets.ack(owner,sequence))),error->{inventorySnapshot(s,owner);enqueue(s,0,InventoryPackets.ack(owner,sequence));enqueue(s,0,GamePackets.chat(error));});return;}
        if(id==1138){var request=inventories.itemSlotRequest(false,body);int owner=request.owner(),sequence=request.sequence(),slot=request.slot();Inventory.Address target=request.target(),source=request.source();if(owner!=0||target==null||!StorageLayout.validAddress(target)||source!=null&&!StorageLayout.validAddress(source))throw new IOException("artifact_socket_request");if(!validInventoryTransfer(s,new InventoryTransfer(id,new InventoryPackets.Request(owner,sequence,target,source==null?List.of():List.of(source),0,false,-1),s.inventoryScreen.page()))){inventorySnapshot(s,owner);enqueue(s,0,InventoryPackets.ack(owner,sequence));return;}inventories.socket(character(s),target,source,slot,s.grant.name(),plan->inventoryChanged(s,plan,()->enqueue(s,0,InventoryPackets.ack(owner,sequence))),error->{inventorySnapshot(s,0);enqueue(s,0,InventoryPackets.ack(owner,sequence));if(!error.equals("inventory_busy"))enqueue(s,0,GamePackets.chat(switch(error){
            case "artifact_not_researched"->"Сначала отнеси артефакт исследователю.";case "artifact_socket_capacity"->"В контейнере больше нет места.";case "attachment_incompatible"->"Этот артефакт сюда не подходит.";default->"Не получилось ("+error+").";}));});return;}
        if(id==352||id==383||id==1037||id==1676){
            var in=Wire.input(body);var change=new JsonObject();
            if(id==1037&&s.rust)change=RustIncoming.showcase(body);
            else if(id==352||id==383){
                if(body.length!=1||(body[0]!=0&&body[0]!=1))throw new IOException("invalid_profile_visibility");
                change.addProperty(id==352?"profileHideStats":"profileHideAchievements",in.readBoolean());
            }else{
                int count=in.readInt();if(count<0||count>4)throw new IOException("invalid_profile_pins");
                var pins=new com.google.gson.JsonArray();var unique=new HashSet<String>();
                for(int i=0;i<count;i++){
                    String pin=in.readUTF();if(pin.isBlank()||pin.length()>128||!unique.add(pin))throw new IOException("invalid_profile_pin");
                    pins.add(pin);
                }
                if(in.available()!=0)throw new IOException("profile_pins_trailing");
                change.add(id==1037?"profilePinnedStats":"profilePinnedAchievements",pins);
            }
            inventories.mutate(character(s),before->before.replace(Map.of(),0),change,plan->{},
                failure->enqueueOrRetire(s,GamePackets.chat("Не удалось сохранить настройки профиля: "+failure)));return;
        }
        if(id==536){
            var progress=new JsonObject();
            byte[] card=nativePackets.profileCard(body);
            byte[] attribute=nativePackets.cardAttribute(card);
            progress.addProperty("profileCard",Base64.getEncoder().encodeToString(card));
            inventories.mutate(character(s),before->before.replace(Map.of(),0),progress,plan->{
                s.cardAttribute=attribute;
                for(Session peer:List.copyOf(sessions.values()))if(peer.ready)
                    enqueueOrRetire(peer,GamePackets.attributes(tick,peer==s?0:s.entity,Map.of(235,attribute)));
            },
                failure->enqueueOrRetire(s,GamePackets.chat("Не удалось сохранить оформление: "+failure)));
            return;
        }
        if(id==843){
            var input=Wire.input(body);
            String description=input.readUTF();
            if(input.available()!=0||description.length()>800)throw new IOException("invalid_profile_description");
            var progress=new JsonObject();progress.addProperty("profileDescription",description);
            inventories.mutate(character(s),before->before.replace(Map.of(),0),progress,plan->{},
                failure->enqueueOrRetire(s,GamePackets.chat("Не удалось сохранить описание: "+failure)));
            return;
        }
        if(id==584){
            if(body.length!=1||(body[0]!=0&&body[0]!=1))throw new IOException("invalid_detector_switch");
            operateDetector(s,body[0]!=0,0);
            return;
        }
        if(nativeSocial(s,id,body))return;
        if(id==BarricadePlacementPackets.ID){placeBarricade(s,BarricadePlacementPackets.read(body));return;}
        if(id==1060){receiveChat(s,body);return;}
        if(id==10203){enqueue(s,0,Wire.frame(10204,body));return;}
        if(id==1345||id==1978){if(s.respawning)return;ClientPackets.Input input=nativePackets.input(body,id==1978,s.rust);if(input.tick()<s.clientTick)return;s.clientTick=input.tick();if(!s.rust&&s.skyShown<3&&System.nanoTime()>=s.skyNext)sky(s);if(vehicles.driving(s)!=null){if(input.yaw()!=null){s.yaw=input.yaw();s.pitch=input.pitch();}if(vehicleActions.windowView(s,System.nanoTime())){s.animation.input(input.motion());inputButtons(s,input.buttons());}s.lastInput=System.nanoTime();inputs++;return;}if(!input.blockBatch().deltas().isEmpty())nativeBlockBatch(s,input.blockBatch());boolean acceptedPosition=false;if(input.position()!=null){double[] pos=input.position();if(Math.abs(pos[0])<=30_000_001&&Math.abs(pos[2])<=30_000_001&&Math.abs(pos[1])<=30_000_001){if(!s.scaleSaving&&s.scaleChange==null&&s.teleport==null&&s.teleportGuard.accept(point(pos),System.nanoTime())){s.pos=pos;acceptedPosition=true;requestPortal(s,false);}else staleTeleportInputs++;}}if(input.yaw()!=null){s.yaw=input.yaw();s.pitch=input.pitch();}s.motion.input(input,acceptedPosition);s.posture.input(input,s.motion.ground(),s.motion.speed());if(input.mode()==5&&s.mode!=5&&s.hp>0)s.stamina=staminaRules.enterSprint(s.stamina);s.mode=input.mode();s.lastInput=System.nanoTime();if(input.stamina()!=null){s.reportedStamina=input.stamina();s.observedStamina=input.stamina();}s.speed=s.motion.speed();s.velocity=s.motion.velocity();s.ground=s.motion.ground();s.animation.input(input.motion());s.animation.sit(input.seat());inputButtons(s,input.buttons());inputs++;return;}
        if(id==1356){for(var entry:ChunkManifestPackets.requests(body)){if(entry.release())releaseChunk(s,chunkKey(entry.x(),entry.z()));else demandChunk(s,entry);}return;}
        if(id==240){if(body.length==1&&body[0]>=1&&body[0]<=3)enqueue(s,0,Wire.dynamic("1619370828",body));return;}if(id==2059){
            selectAddressedHand(s,HandPackets.readOverride(body));
            return;
        }if(id==271){shot(s,body);return;}if(id==UnderbarrelPackets.ID){UnderbarrelPackets.read(body);launchUnderbarrel(s);return;}if(id==LauncherPackets.ID){LauncherPackets.read(body);launchPrimary(s);return;}
        if(id==WeaponJammingPackets.ID){WeaponJammingPackets.read(body);queueUnjam(s);return;}
        if(id==280){if(body.length!=0&&body.length!=5)throw new IOException("reload_request_size");int ammo=body.length==0?0:ByteBuffer.wrap(body).getInt();if(ammo<0||ammo>65535||body.length==5&&(body[4]<0||body[4]>1))throw new IOException("reload_request_ammunition");followHand(s,s.rustPeer.reloadItem);if(body.length==5&&body[4]==1){queueLauncherReload(s,ammo);return;}queueReload(s,ammo);return;}
        if(id==1013){changeMode(s,body);return;}
        if(id==1661){requestRespawn(s,body);return;}
        if(id==5){var in=Wire.input(body);String cls=in.readUTF();
            if(cls.equals(MapExportLease.REQUEST)){
                if(!s.ready||s.rust||s.grant==null)return;
                byte[] reply=s.exportView.request(in,playerRules.editor(character(s),worldEditors),
                    s.teleport!=null || s.respawning || drones.owned(s)!=null || coasting(s),s.window.radius(),System.nanoTime());
                if(reply!=null)enqueue(s,0,Wire.dynamic(MapExportLease.REPLY,reply));
                return;
            }
            if(cls.equals("szmods.bridge.ProfileEquipmentReady")){if(in.available()!=0)throw new IOException("profile_equipment_capability_size");return;}if(cls.equals("szmods.bridge.PlayerFactionsReady")){if(in.available()!=0)throw new IOException("invalid_roster_capability");s.rosterFactions=true;s.mapSnapshot=null;return;}if(cls.equals("szmods.bridge.FriendListReady")){if(in.available()!=0)throw new IOException("friend_list_capability_size");s.ownFriends=true;s.mapSnapshot=null;return;}if(cls.equals("szmods.bridge.NearbyPlayersReady")){if(in.available()!=0)throw new IOException("nearby_capability_size");s.nearbyCapable=true;return;}if(cls.equals("szmods.bridge.WeaponActionReady")){if(in.available()!=0)throw new IOException("weapon_action_capability_size");s.weaponActionEvents=true;return;}if(cls.equals("szmods.bridge.BoltImpactReady")){if(in.available()!=0)throw new IOException("bolt_capability_size");s.boltImpactEffects=true;return;}if(cls.equals("szmods.bridge.FunnelImpactReady")){if(in.available()!=0)throw new IOException("funnel_capability_size");s.pointFunnelImpacts=true;return;}if(cls.equals(playerscale.ScaleProtocol.INPUT)){scaleHello(s,in.readAllBytes());}else if(cls.equals(EnvironmentWire.INPUT)){try{environmentAccess.request(s.environmentClient,in.readAllBytes(),playerRules.editor(character(s),worldEditors));}catch(Exception failure){environmentAccess.disconnect(s.environmentClient);JsonObject reply=EnvironmentWire.message("ack");reply.addProperty("ok",false);reply.addProperty("error",Objects.toString(failure.getMessage(),failure.getClass().getSimpleName()));enqueue(s,0,EnvironmentAccess.frame(reply));}}else if(cls.equals(WeaponJammingPackets.REQUEST)){WeaponJammingPackets.read(in.readAllBytes());queueUnjam(s);}else if(cls.equals(UnderbarrelPackets.UNLOAD_REQUEST)){unloadLauncher(s,UnderbarrelPackets.unload(in.readAllBytes()));}else if(cls.equals(UnderbarrelPackets.REQUEST)){UnderbarrelPackets.read(in.readAllBytes());launchUnderbarrel(s);}else if(cls.equals(LauncherPackets.REQUEST)){LauncherPackets.read(in.readAllBytes());launchPrimary(s);}else if(cls.equals(GrenadePackets.START)){grenadeStart(s,GrenadePackets.start(in.readAllBytes()));}else if(cls.equals(GrenadePackets.THROW)){grenadeThrow(s,GrenadePackets.read(in.readAllBytes()));}else if(szserver.client.HandPackets.selectionClass(cls)){selectAddressedHand(s,HandPackets.readOverride(in.readAllBytes()));}else if(cls.equals(VrBoltIntent.REQUEST)){vrBolt(s,VrBoltIntent.read(in.readAllBytes()));}else if(cls.equals(PhysicalReload.REQUEST)){physicalRequest(s,in.readAllBytes());}else if(cls.equals(CommandSupport.REQUEST)){completion(s,in.readAllBytes());}else if(cls.equals(StatTuningPackets.REQUEST)){receiveTuning(s,StatTuningPackets.read(in.readAllBytes()));}else if(cls.equals(Vehicles.INPUT)){vehicle(s,in.readAllBytes());}else if(FpvPackets.inputClass(cls)){fpv(s,in.readAllBytes());}else if(cls.equals("1618367864")){anomalyVelocityEcho(in.readAllBytes());}else if(cls.equals("804507492")){anomalyForceEcho(in.readAllBytes());}else if(cls.equals("1552498486")){anomalyStrengthSave(s,in.readAllBytes());}else if(cls.equals("1019975257")){anomalyConfigurationSave(s,in.readAllBytes());}else if(SceneConfigurationPackets.requestClass(cls)){sceneConfiguration(s,in.readAllBytes());}else if(SceneConfigurationPackets.saveClass(cls)){sceneConfigurationSave(s,in.readAllBytes(),false);}else if(SceneConfigurationPackets.settingsClass(cls)){sceneConfigurationSave(s,in.readAllBytes(),true);}else if(szserver.client.SceneEditPackets.kind(cls)!=null){sceneEdit(s,szserver.client.SceneEditPackets.kind(cls),in.readAllBytes());}else if(cls.equals("146340354")){nativeDestroy(s,in.readAllBytes());}else if(cls.equals("1056067431")){NativeBlockPackets.target(in.readAllBytes(),false);nativeBlockIntents++;}else if(szserver.client.PortalPackets.useClass(cls)){nativeBlockIntents++;szserver.client.PortalPackets.emptyHand(in.readAllBytes());}else if(szserver.client.TeleportPackets.mapClass(cls)){try{teleport(s,TeleportCommands.map(in.readAllBytes()),"Телепортация по карте выполнена.");}catch(IllegalArgumentException error){enqueue(s,0,GamePackets.chat(error.getMessage()));}}else if(szserver.client.PermissionPackets.modeClass(cls)){changeMode(s,in.readAllBytes());}else if(cls.equals("1102124358")){requestRespawn(s,in.readAllBytes());}else if(cls.equals(BarricadePlacementPackets.TYPE)){placeBarricade(s,BarricadePlacementPackets.read(in.readAllBytes()));}else if(cls.equals("677917411")){receiveChat(s,in.readAllBytes());}return;}
        if(unknown.containsKey(id)||unknown.size()<128)unknown.merge(id,1L,Long::sum);if(unknown.size()>256)unknown.clear();
    }
    private void repairNativeBlock(Session s,World.Block p){long key=szserver.world.BlockOverlays.key(Math.floorDiv(p.x(),16),Math.floorDiv(p.z(),16));if(!s.blockRepairs.containsKey(key)&&s.blockRepairs.size()>=9)return;BlockRepair repair=s.blockRepairs.computeIfAbsent(key,k->new BlockRepair());if(repair.points.size()<32)repair.points.add(p);}
    private static byte[] vehicleFrame(VehicleWire state){return Wire.frame(1501,Wire.bytes(out->{out.writeUTF(Vehicles.SNAPSHOT);out.write(state.encode());}));}
    private void vehicle(Session s,byte[] body){
        VehicleWire request=null;
        try{
            request=VehicleWire.decode(body);long now=System.nanoTime();if(request.op!=VehicleWire.STATE&&request.op!=VehicleWire.CONTACT&&request.op!=VehicleWire.SEAT_HEARTBEAT)System.out.println("SC Vehicles lifecycle op="+request.op+" player="+s.entity);
            if(request.op==VehicleWire.HELLO){vehicles.seatSupport(s,request.sequence>=VehicleSeats.VERSION);s.vehicleInteractions=request.sequence>=VehicleWire.INTERACTION_VERSION;s.vehicleContacts=request.sequence>=VehicleWire.CONTACT_VERSION;s.vehicleArticulation=request.sequence>=VehicleWire.ARTICULATION_VERSION;s.vehicleFleet=request.sequence>=VehicleWire.FLEET_VERSION;VehicleWire hello=new VehicleWire();hello.op=VehicleWire.SNAPSHOT;hello.sequence=vehicles.seatSupport(s)?VehicleSeats.VERSION:s.vehicleInteractions?VehicleWire.INTERACTION_VERSION:s.vehicleContacts?VehicleWire.CONTACT_VERSION:s.vehicleFleet?VehicleWire.FLEET_VERSION:s.vehicleArticulation?VehicleWire.ARTICULATION_VERSION:0;enqueueOrRetire(s,vehicleFrame(hello));if(!s.vehicleCapable){s.vehicleCapable=true;
                // Early legacy-framed terrain may already have been acknowledged by the
                // transport but rejected by the native RPC decoder. Reissue those chunks
                // through the negotiated current envelope, without truncating either lane.
                for(long key:new ArrayList<>(s.chunks)){releaseChunk(s,key);chunk(s,(int)(key>>32),(int)key);}
                for(var car:vehicles.all())emitVehicleTo(s,car,VehicleWire.SNAPSHOT);if(s.vehicleContacts)for(var link:vehicleContacts.all())emitVehicleContactTo(s,link.owner(),link.state());if(s.vehicleInteractions)for(var action:vehicleActions.all())emitVehicleActionTo(s,action.owner(),vehicleActions.snapshot(action,now));}return;}
            if(!s.vehicleFleet&&(request.model!=0||vehicles.get(request.id)!=null&&vehicles.get(request.id).state.model!=0))throw new Vehicles.Rejected(2);
            boolean lifecycle=request.op==VehicleWire.SPAWN||request.op==VehicleWire.REMOVE||request.op==VehicleWire.EXIT;
            if(!s.vehicleCapable||!lifecycle&&(s.hp<=0||s.respawning||s.teleport!=null))throw new Vehicles.Rejected(2);
            if(request.op==VehicleWire.SEAT_HEARTBEAT){if(!vehicles.seatSupport(s))throw new Vehicles.Rejected(2);vehicles.heartbeat(s,request,now);return;}
            if(request.op==VehicleWire.CONTACT){
                if(!s.vehicleContacts||vehicles.driving(s)!=null&&!request.id.equals(VehicleWire.ZERO))throw new Vehicles.Rejected(2);
                VehicleWire contact=vehicleContacts.update(s,request,vehicles.get(request.id),s.pos,now);
                if(contact!=null)emitVehicleContact(s,contact);return;
            }
            Vehicles.Car<Session> car;
            if(!lifecycle&&request.op!=VehicleWire.STATE){if(now-s.vehicleCommandAt<150_000_000L)throw new Vehicles.Rejected(2);s.vehicleCommandAt=now;}
            switch(request.op){
                case VehicleWire.SPAWN -> {car=vehicles.spawn(s,request,s.pos,now);emitVehicle(car,VehicleWire.SNAPSHOT);}
                case VehicleWire.ENTER -> {
                    if(piloting(s)||s.knock.down())throw new Vehicles.Rejected(2);car=vehicles.get(request.id);double[] start=null;int seat=vehicles.seatSupport(s)&&request.sequence>0?request.sequence-1:0;if(car==null||!VehicleSeats.valid(car.state.model,seat))throw new Vehicles.Rejected(2);
                    if(s.vehicleInteractions&&VehicleActionProfiles.ENABLED[car.state.model]){
                        if(car.state.speed>1.5)throw new Vehicles.Rejected(2);
                        start=VehicleAction.local(car.state,s.pos);
                        // Remote boarding still begins at the vehicle, at a plausible door height.
                        start[1]=Math.max(0,Math.min(VehicleTypes.HEIGHT[car.state.model],start[1]+.82));
                    }
                    car=vehicles.enter(s,request.id,seat,now);detachVehicleContact(s);fpvPose(s);
                    if(start!=null){VehicleWire action=new VehicleWire();action.flags=VehicleAction.ENTER;emitVehicleAction(s,vehicleActions.begin(s,action,car,start,now));}
                    vehicleSeat(s,car.state);emitVehicle(car,VehicleWire.SNAPSHOT);
                }
                case VehicleWire.STATE -> {
                    var prior=vehicles.get(request.id);VehicleWire before=prior==null?null:prior.state;long updated=prior==null?now:prior.updated;
                    car=vehicles.state(s,request,now);
                    if(car!=null){for(Session occupant:car.occupants())vehicleSeat(occupant,car.state);emitVehicle(car,VehicleWire.SNAPSHOT);vehicleImpact(s,before,car.state,(now-updated)/1e9,now);}
                }
                case VehicleWire.EXIT -> {
                    car=vehicles.get(request.id);int seat=Vehicles.seat(car,s);if(seat<0)throw new Vehicles.Rejected(2);
                    double[] feet=VehicleAction.exitFeet(car.state,request);
                    double[] fallback=VehicleAction.fallbackExit(car.state,seat);
                    if(Math.hypot(Math.hypot(feet[0]-fallback[0],feet[2]-fallback[2]),feet[1]-fallback[1])>4)feet=fallback;
                    var playing=vehicleActions.get(s);
                    if(playing!=null&&playing.state().flags==VehicleAction.EXIT){
                        double[] end=VehicleAction.local(car.state,new double[]{feet[0],feet[1]+.82,feet[2]});
                        playing.state().vx=(float)end[0];playing.state().vy=(float)end[1];playing.state().vz=(float)end[2];
                        emitVehicleAction(s,vehicleActions.snapshot(playing,now));
                    }
                    vehicles.exit(car,s);
                    releaseVehicleOccupant(s,car.state,seat,feet);
                    emitVehicle(car,VehicleWire.SNAPSHOT);
                }
                case VehicleWire.ACTION -> {
                    if(Boolean.getBoolean("sz.vehicle.actions.audit"))System.out.println("Vehicle action request kind="+request.flags+" supported="+s.vehicleInteractions+" busy="+vehicleActions.busy(s,now)+" prior="+(vehicleActions.get(s)==null?0:vehicleActions.get(s).state().flags));
                    var drone=drones.owned(s);if(!s.vehicleInteractions||drone!=null&&drone.piloting()||request.flags==VehicleAction.ENTER)throw new Vehicles.Rejected(2);
                    car=vehicles.get(request.id);if(request.flags==0){if(Vehicles.seat(car,s)<0)throw new Vehicles.Rejected(2);emitVehicleAction(s,vehicleActions.cancelExit(s,now));}else emitVehicleAction(s,vehicleActions.begin(s,request,car,car==null?null:VehicleSeats.seat(car.state.model,Math.max(0,Vehicles.seat(car,s))),now));
                }
                case VehicleWire.REMOVE -> {
                    car=vehicles.remove(request.id);
                    emitVehicle(car,VehicleWire.DESPAWN);
                    for(Session owner:car.occupants()){
                        int seat=Vehicles.seat(car,owner);
                        releaseVehicleOccupant(owner,car.state,seat,VehicleAction.fallbackExit(car.state,seat));
                    }
                    for(var link:vehicleContacts.all())if(link.state().id.equals(car.state.id))detachVehicleContact(link.owner());
                }
                default -> throw new Vehicles.Rejected(2);
            }
        }catch(IllegalArgumentException error){VehicleWire denied=new VehicleWire();denied.op=VehicleWire.DENIED;denied.id=request==null?VehicleWire.ZERO:request.id;denied.sequence=error instanceof Vehicles.Rejected r?r.code:2;enqueueOrRetire(s,vehicleFrame(denied));}
    }
    private void releaseVehicleOccupant(Session owner,VehicleWire car,int seat,double[] feet){
        if(owner.hp>0&&!owner.respawning&&owner.teleport==null){
            owner.pos=feet;
            owner.velocity=VehicleAction.exitVelocity(car,seat);
            owner.motion.reset();
            owner.speed=Math.hypot(Math.hypot(owner.velocity[0],owner.velocity[2]),owner.velocity[1]);
            owner.ground=car.speed<1.5;
        }
        emitVehicleSeatClear(owner);
        clearVehicleAction(owner);
    }
    private void vehicleImpact(Session driver,VehicleWire before,VehicleWire after,double seconds,long now){
        if(!VehicleImpacts.moving(before,after,seconds))return;
        Set<Session> riders=Collections.newSetFromMap(new IdentityHashMap<>());
        for(var link:vehicleContacts.all())if(link.state().id.equals(after.id)&&now-link.updated()<1_500_000_000L)riders.add(link.owner());
        for(Session victim:new ArrayList<>(sessions.values())){
            if(driver.gameplayMode!=PlayerRules.Mode.STALKER||victim==driver&&vehicles.driving(driver)!=null||!victim.ready||victim.hp<=0||victim.respawning||victim.teleport!=null||victim.gameplayMode!=PlayerRules.Mode.STALKER||vehicles.driving(victim)!=null||riders.contains(victim))continue;
            var hit=VehicleImpacts.hit(before,after,seconds,victim.pos,victim.velocity,CharacterScale.height(victim.posture.locomotion(),victim.characterScale),CharacterScale.radius(victim.characterScale));if(hit==null)continue;
            detachVehicleContact(victim);victim.velocity=hit.velocity();
            damage(driver,driver==victim?DeathSource.NATURAL:DeathSource.VEHICLE,victim,victim.hp,new double[]{after.x,after.y,after.z},hit.point(),hit.impulse(),false);
        }
        for(var clone:clones.all())if(clone.health>0){var hit=VehicleImpacts.hit(before,after,seconds,clone.state.position,new double[3],CharacterScale.height(clone.state.locomotion,clone.state.scale),CharacterScale.radius(clone.state.scale));if(hit!=null)damageClone(driver,driver.grant.name(),clone,clone.health,hit.point(),hit.impulse(),false,hit.velocity());}
        if(vehicleBotImpacts==null)vehicleBotImpacts=new HashMap<>();
        vehicleBotImpacts.entrySet().removeIf(e->e.getValue().expires()<now);
        for(var victim:world.snapshot().entities()){
            if(victim.health()<=0||victim.traversal()!=null&&victim.traversal().seat()!=null&&vehicles.get(victim.traversal().seat().object())!=null)continue;
            double reach=scvehicles.protocol.VehicleTypes.LENGTH[after.model]+scvehicles.protocol.VehicleTypes.WIDTH[after.model]+seconds*55+16;if(Math.abs(victim.x()-after.x)>reach||Math.abs(victim.y()-after.y)>reach||Math.abs(victim.z()-after.z)>reach)continue;
            BotKey key=botKey(victim);if(vehicleBotImpacts.containsKey(key))continue;
            var bounds=victim.body();double radius=Math.max(.15,Math.max(bounds.xx()-bounds.x(),bounds.zz()-bounds.z())*.5);double[] foot={(bounds.x()+bounds.xx())*.5,bounds.y(),(bounds.z()+bounds.zz())*.5};
            var hit=VehicleImpacts.hit(before,after,seconds,foot,new double[]{victim.vx(),victim.vy(),victim.vz()},bounds.yy()-bounds.y(),radius);if(hit==null)continue;
            vehicleBotImpacts.put(key,new VehicleImpacts.Pending(hit,now+500_000_000L));damageBot(driver,victim,(float)(victim.health()*Math.max(1,living.toughness(victim.id()))),false);
        }
    }
    private void vehicleSeat(Session s,VehicleWire car){
        var action=vehicleActions.get(s);int index=Math.max(0,Vehicles.seat(vehicles.get(car.id),s));double[] seat=action==null?VehicleSeats.seat(car.model,index):VehicleAction.anchor(action.state(),VehicleActions.progress(action,System.nanoTime()));
        double cg=scvehicles.protocol.VehicleTypes.CG[car.model],cy=Math.cos(car.yaw),sy=Math.sin(car.yaw),cp=Math.cos(car.pitch),sp=Math.sin(car.pitch),cr=Math.cos(car.roll),sr=Math.sin(car.roll);
        double lx=seat[0]*cr-(seat[1]-cg)*sr,ly=seat[0]*sr+(seat[1]-cg)*cr,lz=seat[2],ry=ly*cp-lz*sp,rz=ly*sp+lz*cp;
        // Ordinary actor replication carries feet; interaction anchors carry the pelvis.
        s.pos=new double[]{car.x+lx*cy+rz*sy,car.y+cg+ry-.82,car.z-lx*sy+rz*cy};s.velocity=new double[]{car.vx,car.vy,car.vz};s.speed=car.speed;s.ground=(car.flags&2)!=0;s.lastInput=System.nanoTime();s.stamina=1;s.posture.set(vehicleActions.windowView(s,System.nanoTime())?0:11,vehicleActions.windowView(s,System.nanoTime())?0:11);
    }
    private void emitVehicleTo(Session viewer,Vehicles.Car<Session> car,int op){
        if(car.state.model!=0&&!viewer.vehicleFleet)return;VehicleWire state=Vehicles.snapshot(car,op,car.driver==null?-1:viewer==car.driver?0:car.driver.entity,viewer.vehicleArticulation);enqueueOrRetire(viewer,vehicleFrame(state));
        if(op!=VehicleWire.DESPAWN){emitVehicleSeatsTo(viewer,car);if(viewer.vehicleInteractions)for(Session owner:car.occupants()){var playing=vehicleActions.get(owner);if(playing!=null)emitVehicleActionTo(viewer,owner,vehicleActions.snapshot(playing,System.nanoTime()));}}
    }
    private void emitVehicleSeatsTo(Session viewer,Vehicles.Car<Session> car){
        if(!viewer.ready||!vehicles.seatSupport(viewer))return;
        for(Session owner:car.occupants()){VehicleWire seat=new VehicleWire();seat.op=VehicleWire.SEAT_SNAPSHOT;seat.id=car.state.id;seat.model=car.state.model;seat.driver=viewer==owner?0:owner.entity;seat.steer=Vehicles.seat(car,owner);seat.sequence=vehicles.nextSeatSequence();enqueueOrRetire(viewer,vehicleFrame(seat));}
    }
    private void emitVehicleSeatClear(Session owner){
        if(owner.hp>0&&!owner.respawning){owner.posture.set(0,0);fpvPose(owner);}
        for(Session viewer:new ArrayList<>(sessions.values()))if(viewer.ready&&vehicles.seatSupport(viewer)){VehicleWire seat=new VehicleWire();seat.op=VehicleWire.SEAT_SNAPSHOT;seat.driver=viewer==owner?0:owner.entity;seat.sequence=vehicles.nextSeatSequence();enqueueOrRetire(viewer,vehicleFrame(seat));}
    }
    private void emitVehicle(Vehicles.Car<Session> car,int op){for(Session viewer:new ArrayList<>(sessions.values()))if(viewer.ready&&viewer.vehicleCapable)emitVehicleTo(viewer,car,op);}
    private void emitVehicleContactTo(Session viewer,Session owner,VehicleWire contact){
        if(!viewer.ready||!viewer.vehicleContacts)return;
        VehicleWire copy=contact.copy();copy.sequence=++vehicleContactSequence;copy.driver=viewer==owner?0:owner.entity;enqueueOrRetire(viewer,vehicleFrame(copy));
    }
    private void emitVehicleContact(Session owner,VehicleWire contact){for(Session viewer:new ArrayList<>(sessions.values()))emitVehicleContactTo(viewer,owner,contact);}
    private void detachVehicleContact(Session owner){VehicleWire contact=vehicleContacts.detach(owner);if(contact!=null)emitVehicleContact(owner,contact);}
    private void emitVehicleActionTo(Session viewer,Session owner,VehicleWire action){if(!viewer.ready||!viewer.vehicleInteractions)return;VehicleWire copy=action.copy();copy.driver=viewer==owner?0:owner.entity;enqueueOrRetire(viewer,vehicleFrame(copy));}
    private void emitVehicleAction(Session owner,VehicleWire action){for(Session viewer:new ArrayList<>(sessions.values()))emitVehicleActionTo(viewer,owner,action);}
    private void clearVehicleAction(Session owner){VehicleWire clear=vehicleActions.clear(owner);if(clear!=null)emitVehicleAction(owner,clear);}
    private void advanceVehicles(long now){
        for(var action:vehicleActions.all()){
            Session owner=action.owner();var car=vehicles.get(action.state().id);
            if(sessions.get(owner.address)!=owner||owner.hp<=0||owner.respawning||owner.teleport!=null||Vehicles.seat(car,owner)<0){clearVehicleAction(owner);continue;}
            // The pilot rechecks the current native capsule/floor before final release.
            // Missing completion cancels the exit; it never teleports through unknown scenery.
            if(action.state().flags==VehicleAction.EXIT&&(now-action.started())*1e-9>action.state().speed+2){emitVehicleAction(owner,vehicleActions.cancelExit(owner,now));}
        }
        for(var link:vehicleContacts.expired(now,l->vehicles.get(l.state().id)!=null&&l.owner().ready&&l.owner().hp>0&&!l.owner().respawning&&l.owner().teleport==null&&vehicles.driving(l.owner())==null)){
            VehicleWire detached=new VehicleWire();detached.op=VehicleWire.CONTACT_SNAPSHOT;detached.sequence=link.state().sequence;emitVehicleContact(link.owner(),detached);
        }
        for(var car:vehicles.expiredPassengers(now,owner->{emitVehicleSeatClear(owner);clearVehicleAction(owner);}))emitVehicle(car,VehicleWire.SNAPSHOT);
        for(var car:vehicles.expired(now,owner->{emitVehicleSeatClear(owner);clearVehicleAction(owner);}))emitVehicle(car,vehicles.get(car.state.id)==car?VehicleWire.SNAPSHOT:VehicleWire.DESPAWN);
        for(var car:vehicles.stalledCoasts(now))emitVehicle(car,VehicleWire.SNAPSHOT);
        for(var car:vehicles.all()){
            for(Session owner:car.occupants())if(owner.hp<=0||owner.respawning||owner.teleport!=null){vehicles.detach(owner);emitVehicleSeatClear(owner);clearVehicleAction(owner);emitVehicle(car,VehicleWire.SNAPSHOT);}else vehicleSeat(owner,car.state);
            // Parked passengers also need current membership and action clocks.
            if(!car.passengers.isEmpty()&&(car.driver==null||now-car.updated>250_000_000L))emitVehicle(car,VehicleWire.SNAPSHOT);
        }
    }
    private void fpv(Session s,byte[] body){
        FpvPackets.Request r=null;
        try{
            r=FpvPackets.request(body);long now=System.nanoTime();
            if(r.operation()==4){s.fpvCapable=true;return;}
            if(!s.fpvCapable)throw new IllegalArgumentException("fpv_capability_required");
            if(r.operation()==6){recallFpv(s);return;}
            if(r.operation()==10){toggleFpv(s);return;}
            if(s.hp<=0||s.respawning||s.teleport!=null)throw new IllegalArgumentException("drone_owner_not_ready");
            switch(r.operation()){
                // These remaining legacy entry points must not start competing server flight
                // or consume an item before production placement validation is ported.
                case 1,5 -> throw new IllegalArgumentException("fpv_server_flight_disabled");
                case 11 -> placeFpv(s,r);
                case 12 -> {
                    if(vehicles.driving(s)!=null)throw new IllegalArgumentException("exit_vehicle_first");
                    drones.require(s,r.id());ItemStack controller=inventory(s).at(new Inventory.Address(r.aggregate(),r.container(),r.slot()));
                    if(controller==null||controller.id()!=10501)throw new IllegalArgumentException("fpv_item_missing");
                    var drone=drones.piloting(s,r.id(),true);fpvPose(s);emitFpv(drone,"connected");
                }
                case 13 -> {var drone=drones.piloting(s,r.id(),false);fpvPose(s);emitFpv(drone,"detached");}
                case 9 -> {
                    var p=r.state().position();if(Math.abs(p.x())>30_000_000||Math.abs(p.y())>30_000_000||Math.abs(p.z())>30_000_000)throw new IllegalArgumentException("fpv_position_out_of_bounds");
                    var change=drones.submit(s,r.state(),now);if(change!=null){emitFpv(change.drone(),change.event());if(change.detonated())explodeFpv(change.drone());}
                }
                default -> throw new IllegalArgumentException("invalid_fpv_operation");
            }
        }catch(IOException|IllegalArgumentException error){denyFpv(s,FpvPackets.itemRequestIdentity(body),Objects.toString(error.getMessage(),"fpv_rejected"));}
    }
    private void denyFpv(Session s,UUID id,String error){fpvDenied++;enqueueOrRetire(s,GamePackets.chat(error));if(id!=null&&s.pos!=null){var denied=new FpvPackets.State(id,-1,new FpvPackets.Rotation(1,0,0,0),fpvPosition(s.pos),new FpvPackets.Vector(0,0,0),0,false,false,new FpvPackets.Motors(0,0,0,0),0);enqueueOrRetire(s,Wire.dynamic(FpvPackets.SNAPSHOT,FpvPackets.snapshot(denied,"denied",false)));}}
    private void placeFpv(Session s,FpvPackets.Request request){
        var active=drones.byId(request.id());if(active!=null){if(active.owner()!=s)throw new IllegalArgumentException("drone_not_owned");emitFpv(active,"placed");return;}
        if(s.fpvUsed.contains(request.id()))throw new IllegalArgumentException("fpv_drone_identity_already_used");if(s.fpvUsed.size()>=1024)throw new IllegalArgumentException("fpv_drone_identity_limit");
        var sameId=fpvPlacementIds.get(request.id());if(sameId!=null){if(sameId.owner!=s)throw new IllegalArgumentException("drone_not_owned");return;}
        UUID character=character(s);if(fpvPlacements.containsKey(character)||fpvPlacements.size()>=32||inventories.busy(character))throw new IllegalArgumentException("fpv_placement_busy");drones.checkDeploy(s,request.id());
        ItemStack item=inventory(s).at(new Inventory.Address(1,0,request.slot()));if(item==null||item.id()!=12447)throw new IllegalArgumentException("fpv_item_missing");
        var p=request.position();var geometry=fpvMap.placement(point(s.pos),new World.Vec(p.x(),p.y(),p.z()));var admission=fpvReceipts.prepare(character,request.id(),request.slot(),p,inventories.fpvPending(character));
        var pending=new FpvPlacementTask(s,character,request,geometry,admission);fpvPlacements.put(character,pending);fpvPlacementIds.put(request.id(),pending);
    }
    private void finishFpvPlacement(FpvPlacementTask task){fpvPlacements.remove(task.character,task);fpvPlacementIds.remove(task.request.id(),task);}
    private boolean fpvPlacementOwner(FpvPlacementTask task){Session s=task.owner;return sessions.get(s.address)==s&&s.ready&&s.hp>0&&!s.knock.down()&&!s.respawning&&s.teleport==null&&s.life==task.life;}
    private void advanceFpvPlacements(){
        for(var task:new ArrayList<>(fpvPlacements.values())){
            try{
                if(task.error!=null)throw new IllegalArgumentException(task.error);
                if(!task.debitStarted){
                    if(!fpvPlacementOwner(task))throw new IllegalArgumentException("drone_owner_not_ready");if(System.nanoTime()>task.deadline)throw new IllegalArgumentException("fpv_placement_timeout");
                    if(!task.geometry.isDone()||!task.admission.isDone())continue;
                    var geometry=task.geometry.join();var admission=task.admission.join();if(!Arrays.equals(task.operator,task.owner.pos)){task.operator=task.owner.pos.clone();var p=task.request.position();task.geometry=fpvMap.placement(point(task.operator),new World.Vec(p.x(),p.y(),p.z()));continue;}geometry.checkCurrent();drones.checkDeploy(task.owner,task.request.id());
                    task.debitStarted=true;inventories.spendFpv(admission,receipt->task.receipt=fpvReceipts.committed(receipt),error->task.error=error);continue;
                }
                if(task.receipt==null||!task.receipt.isDone())continue;task.receipt.join();finishFpvPlacement(task);
                if(fpvPlacementOwner(task)){Session owner=task.owner;owner.fpvUsed.add(task.request.id());owner.fpvOwnerSent=0;fpvPlaced++;var drone=drones.deploy(owner,task.request.id(),task.request.position(),false,System.nanoTime());try{inventorySnapshot(owner,0);}catch(IllegalStateException slow){remove(owner);}if(drones.owned(owner)==drone)emitFpv(drone,"placed");}
            }catch(CompletionException|IllegalArgumentException error){finishFpvPlacement(task);Throwable cause=error;while(cause instanceof CompletionException&&cause.getCause()!=null)cause=cause.getCause();denyFpv(task.owner,task.request.id(),Objects.toString(cause.getMessage(),"fpv_placement_failed"));}
        }
    }
    private static FpvPackets.Vector fpvPosition(double[] p){return new FpvPackets.Vector((float)p[0],(float)p[1],(float)p[2]);}
    private final FpvPlacementSettings fpvUseSettings;
    private void toggleFpv(Session s){
        if(!s.fpvCapable)throw new IllegalArgumentException("fpv_capability_required");
        if(fpvPlacements.containsKey(character(s)))throw new IllegalArgumentException("fpv_placement_busy");
        if(drones.owned(s)!=null){recallFpv(s);return;}
        ItemStack held=inventory(s).at(new Inventory.Address(0,s.handContainer,0));fpvUseSettings.requireToggleItem(playerRules.entitled(character(s)),held==null?null:held.id());
        if(s.hp<=0||s.respawning||s.teleport!=null)throw new IllegalArgumentException("drone_owner_not_ready");
        s.fpvOwnerSent=0;var drone=drones.deploy(s,UUID.randomUUID(),new FpvPackets.Vector((float)s.pos[0],(float)(s.pos[1]+1.1),(float)s.pos[2]),true,System.nanoTime());fpvPose(s);emitFpv(drone,null);
    }
    private void recallFpv(Session s){var change=drones.recall(s);if(change!=null)emitFpv(change.drone(),change.event());}
    private boolean fpvNear(Session s,FpvPackets.Vector p){double x=s.pos[0]-p.x(),y=s.pos[1]-p.y(),z=s.pos[2]-p.z();return x*x+y*y+z*z<=256d*256;}
    private void emitFpv(FpvDrones.Drone<Session> drone,String event){
        var state=drone.state();UUID id=state.id();Session owner=drone.owner();long now=System.nanoTime();boolean terminal="exploded".equals(event)||"recalled".equals(event);
        if(terminal)fpvPose(owner);
        String worldEvent=terminal||"landed".equals(event)?event:null;
        Set<Session> previous=droneObservers.getOrDefault(id,Set.of()),next=new HashSet<>();
        byte[] removed=Wire.dynamic(FpvPackets.SNAPSHOT,FpvPackets.snapshot(state,"recalled",true));
        for(Session viewer:new ArrayList<>(sessions.values()))if(viewer.ready&&viewer.fpvCapable){
            boolean visible=viewer==owner||fpvNear(viewer,state.position());
            if(visible){next.add(viewer);long last=viewer.fpvWorldSent.getOrDefault(id,0L);if(terminal||now-last>=35_000_000L){enqueueOrRetire(viewer,Wire.dynamic(FpvPackets.SNAPSHOT,FpvPackets.snapshot(state,worldEvent,true)));if(!terminal&&drones.owned(owner)!=drone)return;if(sessions.get(viewer.address)==viewer)viewer.fpvWorldSent.put(id,now);}}
            else if(previous.contains(viewer)){enqueueOrRetire(viewer,removed);viewer.fpvWorldSent.remove(id);}
        }
        if(terminal){droneObservers.remove(id);for(Session viewer:sessions.values())viewer.fpvWorldSent.remove(id);}else if(drones.owned(owner)==drone)droneObservers.put(id,next);
        if(sessions.get(owner.address)==owner&&owner.fpvCapable&&(event!=null||now-owner.fpvOwnerSent>=50_000_000L)){enqueueOrRetire(owner,Wire.dynamic(FpvPackets.SNAPSHOT,FpvPackets.snapshot(state,event,false)));owner.fpvOwnerSent=now;}
    }
    private void explodeFpv(FpvDrones.Drone<Session> drone){
        // submit() retires before this callback, so duplicate/stale/reentrant packets cannot detonate twice.
        Session owner=drone.owner();var position=drone.state().position();fpvExplosions++;
        double[] origin={position.x(),position.y(),position.z()};
        UUID event=UUID.randomUUID();
        List<GrenadeTarget> targets=new ArrayList<>();
        for(Session victim:sessions.values())if(victim.ready&&victim.hp>0)targets.add(new GrenadeTarget(victim,victim.life,null,null,victim.pos.clone(),victim.stats));
        for(var clone:clones.all())if(clone.health>0)targets.add(new GrenadeTarget(null,0,clone,null,clone.state.position.clone(),clone.state.stats,CharacterScale.height(clone.state.locomotion,clone.state.scale)));
        for(var bot:world.snapshot().entities())if(bot.health()>0)targets.add(new GrenadeTarget(null,0,null,bot,new double[]{bot.x(),bot.y(),bot.z()},bot.stats()));
        for(var victim:targets){float health=victim.player()!=null?victim.player().hp:victim.cloneTarget()!=null?victim.cloneTarget().health:victim.bot().health();float amount=FpvExplosion.damage(position,victim.position(),health,victim.stats());if(amount<=0)continue;
            double[] end={victim.position()[0],victim.position()[1]+.9,victim.position()[2]};
            visibleDamage(origin,end,()->grenadeTargetLive(victim),()->combatBarriers.submit(event,origin,end,contact->Math.max(.001,FpvExplosion.damage(position,grenadeAreaScenes.closestShieldPoint(contact,origin),100,Map.of())),()->grenadeTargetLive(victim),()->{
                if(victim.player()!=null)damage(owner,DeathSource.EXPLOSION.lethal(FpvExplosion.centre(position,victim.position())),victim.player(),amount,origin,null,new double[3],false);
                else if(victim.cloneTarget()!=null)damageClone(owner,victim.cloneTarget(),amount,origin,new double[3],false);
                else damageBot(owner,victim.bot(),amount,false);
            },contact->{}),0);
        }
        byte[] presentation=Wire.dynamic(FpvExplosion.PACKET,fpvExplosion.body(position));
        for(Session viewer:new ArrayList<>(sessions.values()))if(viewer.ready&&(viewer==owner||fpvNear(viewer,position)||drones.owned(viewer)!=null&&fpvDistance(drones.owned(viewer).state().position(),position)<=256d*256))enqueueOrRetire(viewer,presentation);
    }
    private boolean grenadeTargetLive(GrenadeTarget target){
        if(target.player()!=null){var p=target.player();return sessions.get(p.address)==p&&p.life==target.life()&&p.hp>0&&p.gameplayMode==PlayerRules.Mode.STALKER;}
        if(target.cloneTarget()!=null)return clones.live(target.cloneTarget())&&target.cloneTarget().health>0;
        return world.snapshot().entities().stream().anyMatch(b->botKey(b).equals(botKey(target.bot()))&&b.health()>0);
    }
    private void visibleDamage(double[] from,double[] to,java.util.function.BooleanSupplier valid,Runnable apply,int retry){visibleDamage(from,to,valid,apply,retry,System.nanoTime()+1_000_000_000L);}
    private void visibleDamage(double[] from,double[] to,java.util.function.BooleanSupplier valid,Runnable apply,int retry,long deadline){
        if(System.nanoTime()>deadline||!valid.getAsBoolean())return;
        fpvMap.nearestVisible(List.of(new szserver.world.MapObstructionAccess.Ray(point(from),point(to)))).whenComplete((result,error)->{
            if(!combatCompleted.offer(()->{
                if(System.nanoTime()>deadline||!valid.getAsBoolean())return;
                if(error!=null){visibilityErrors++;return;}
                try{result.authorization().checkCurrent();}catch(IllegalArgumentException stale){if(retry<2)visibleDamage(from,to,valid,apply,retry+1,deadline);else visibilityErrors++;return;}
                if(result.index()<0){blockedHits++;return;}apply.run();
            }))combatCompletionDrops.incrementAndGet();
        });
    }
    private boolean hordeVictimLive(World.View actor,HordeCombat.Target target,Session victim,boolean horde){
        if(horde&&(zombies.target()==null||!zombies.target().equals(target.id())))return false;
        if(sessions.get(victim.address)!=victim||victim.life!=target.life()||victim.hp<=0||victim.respawning||victim.teleport!=null||victim.gameplayMode!=PlayerRules.Mode.STALKER)return false;
        var current=world.snapshot().entities().stream().filter(a->botKey(a).equals(botKey(actor))&&a.health()>0).findFirst().orElse(null);
        return current!=null&&HordeCombat.reaches(current,new HordeCombat.Target(target.id(),point(victim.pos),victim.posture.locomotion(),victim.life));
    }
    private void advanceHordeCombat(long now){
        var targets=sessions.values().stream().filter(p->p.ready&&p.hp>0&&!p.respawning&&p.teleport==null&&p.gameplayMode==PlayerRules.Mode.STALKER).map(p->new HordeCombat.Target(character(p),point(p.pos),p.posture.locomotion(),p.life)).toList();
        var actors=world.snapshot().entities();List<HordeCombat.Target> prey=targets;
        if(living.baited()){prey=new ArrayList<>(targets);for(var p:living.prey(actors).entrySet())prey.add(new HordeCombat.Target(p.getKey(),p.getValue(),0,0));}
        meleeStrikes(hordeCombat.advance(zombies.target(),actors,targets,now),true);
        meleeStrikes(livingCombat.advance(null,actors,prey,now),false);
        advanceFighters(now);advanceFrostCrew(actors,now);
    }
    // hostile people
    /** Nobody shoots in the first seconds after a respawn, a teleport or the login. */
    private static final long SPARED=5_000_000_000L;
    private Fighters fighters;private final FighterHost fighterHost=new FighterHost();private long fighterHits;
    private record FighterGun(Fighters.Gun gun,szserver.inventory.WeaponProfile profile,JsonObject ammo){}
    private final Map<Integer,Optional<FighterGun>> fighterGuns=new HashMap<>();
    private final Map<UUID,long[]> exposed=new HashMap<>(); // life, since when he can be attacked
    private final Map<UUID,double[]> bulletLoad=new HashMap<>(); // share of full health lost to them lately, time
    private double property(int item,String key){
        var d=inventories.catalog().get(item);if(d==null||!d.properties().has(key))return 0;try{return d.properties().get(key).getAsDouble();}catch(RuntimeException text){return 0;}
    }
    /** 1 lockpick, 2 newbie, 3 stalker, 4 veteran, 5 master. */
    private double gearRank(int item){
        var d=inventories.catalog().get(item);if(d==null||!d.properties().has("rank"))return 3;
        return switch(d.properties().get("rank").getAsString()){case "PICKLOCK"->1;case "NEWBIE"->2;case "VETERAN"->4;case "MASTER","LEGEND"->5;default->3;};
    }
    /** Head of an NPC, null = the one of his template (zombies). */
    private String face(World.View bot){
        String id=bot.id(),side=living.fighterFaction(id);if("zombie".equals(living.kind(id)))return null;if(side!=null)return szserver.client.NpcFaces.fighter(id,side);
        var spot=living.spotOf(id);if(spot==null)return null;
        return spot.face()!=null?spot.face():szserver.client.NpcFaces.resident(spot.name(),(int)spot.at().x()+":"+(int)spot.at().z());
    }
    private FighterGun fighterWeapon(int item){
        return fighterGuns.computeIfAbsent(item,id->{var weapon=inventories.catalog().get(id);var profile=weapon==null?null:szserver.inventory.WeaponProfile.from(weapon.properties());if(profile==null||profile.rpm()<=0)return Optional.empty();
            var round=inventories.catalog().get(profile.ammunition().get(0));var ammo=round==null?new JsonObject():round.properties();
            return Optional.of(new FighterGun(new Fighters.Gun(id,profile.rpm(),profile.capacity(),profile.reload()<1.2?Math.min(6,profile.reload()*profile.capacity()):profile.reload(),profile.range(),Pellets.count(ammo),profile.rpm()<90&&profile.damage()>60&&Pellets.count(ammo)==1),profile,ammo));}).orElse(null);
    }
    /** North Zone and beyond: another faction is an enemy, whatever side it is on. Looked up once a second. */
    private boolean north(Session s){if(tick>=s.northAt){s.northAt=tick+20;s.north=worldLoot!=null&&WorldLoot.step(worldLoot.locationKey(s.pos[0],s.pos[2]))>=5;}return s.north;}
    private boolean fighterEnemy(String faction,Session player){
        if(faction.equals(StormEvents.FROST))return false;
        try{return !areaRelations.friendly(faction,Factions.nativeName(player.faction),north(player));}catch(IllegalArgumentException outsider){return true;} // military and others outside the six alliances
    }
    private boolean fighterEnemy(String faction,UUID id){if(faction.equals(StormEvents.FROST))return false;for(Session p:sessions.values())if(p.grant!=null&&character(p).equals(id))return fighterEnemy(faction,p);return true;}
    private Fighters.Target fighterTarget(Session p){
        int pose=p.posture.locomotion();boolean down=p.knock.down();
        return new Fighters.Target(character(p),point(p.pos),Math.max(.3,CharacterScale.height(pose,p.characterScale)-.15),p.speed>4.5,down||CharacterScale.height(pose,p.characterScale)<CharacterScale.height(0,p.characterScale)*.85,down,p.life);
    }
    private void advanceFighters(long now){
        if(fighters==null)return;var men=fighterMen();var targets=new ArrayList<Fighters.Target>();
        for(Session p:sessions.values()){
            if(p.grant==null)continue;
            if(!p.ready||p.hp<=0||p.respawning||p.teleport!=null||p.gameplayMode!=PlayerRules.Mode.STALKER||p.choosingFaction||living.nearBase(point(p.pos))){exposed.remove(character(p));continue;}
            var since=exposed.compute(character(p),(k,v)->v==null||v[0]!=p.life?new long[]{p.life,now}:v);if(now-since[1]>=SPARED)targets.add(fighterTarget(p));
        }
        for(var call:living.calls().entrySet())targets.stream().filter(t->t.id().equals(call.getValue())).findFirst().ifPresent(t->fighters.call(call.getKey(),t,men,fighterHost,now));
        for(var shot:fighters.advance(men,targets,fighterHost,now))fighterShot(shot);
        zombieVoices(now);
    }
    private final Map<String,long[]> groans=new HashMap<>(); // next groan, already after somebody
    private void zombieVoices(long now){
        var here=new HashSet<String>();var random=java.util.concurrent.ThreadLocalRandom.current();
        for(var v:world.snapshot().entities()){
            if(!"zombie".equals(living.kind(v.id()))||v.health()<=0)continue;here.add(v.id());
            var g=groans.computeIfAbsent(v.id(),k->new long[]{now+random.nextLong(2_000_000_000L,20_000_000_000L),0});boolean hunting=living.hunting(v.id());
            if(hunting&&g[1]==0){g[0]=now+random.nextLong(5_000_000_000L,12_000_000_000L);shout(v,"zombie","agressive");}
            else if(now>=g[0]){g[0]=now+random.nextLong(hunting?5_000_000_000L:12_000_000_000L,hunting?12_000_000_000L:35_000_000_000L);shout(v,"zombie",hunting?"agressive":"idle");}
            g[1]=hunting?1:0;
        }
        groans.keySet().retainAll(here);
    }
    private void shout(World.View from,String voice,String... kinds){
        Integer entity=botEntities.get(botKey(from));if(entity==null||baseSounds==null)return;byte[] frame=baseSounds.shout(entity,voice,kinds);if(frame==null)return;
        for(Session viewer:sessions.values())if(viewer.ready&&viewer.bots.contains(botKey(from))&&Math.hypot(viewer.pos[0]-from.x(),viewer.pos[2]-from.z())<=50)enqueue(viewer,0,frame);
    }
    private List<Fighters.Man> fighterMen(){return living.men(world.snapshot().entities(),id->{var w=fighterWeapon(id);return w==null?null:w.gun();});}
    private void fighterShot(Fighters.Shot shot){
        var actor=shot.man().view();var key=botKey(actor);Integer entity=botEntities.get(key);if(entity==null)return;var weapon=fighterWeapon(shot.man().gun().item());double[] from=shot.from(),to=shot.to();
        living.shot(actor.id());Session victim=null;for(Session p:sessions.values())if(p.grant!=null&&p.ready&&character(p).equals(shot.target().id()))victim=p;
        int pellets=shot.man().gun().pellets();
        for(Session viewer:sessions.values())if(viewer.ready&&viewer.bots.contains(key)){
            enqueue(viewer,0,Wire.dynamic("1176115659",Wire.bytes(out->{out.writeInt(entity);out.writeBoolean(false);out.writeFloat((float)(60/shot.man().gun().rpm()));})));
            for(int n=0;n<Math.min(6,pellets);n++){double[] end=n==0?to:Fighters.miss(from,to,java.util.concurrent.ThreadLocalRandom.current());enqueue(viewer,0,GamePackets.trajectory(entity,from,end,!shot.hit()||n>0||victim==null?null:viewer==victim?0:victim.entity));}
        }
        if(!shot.hit()||victim==null||weapon==null)return;final Session prey=victim;var faction=shot.man().faction();
        java.util.function.BooleanSupplier valid=()->sessions.get(prey.address)==prey&&prey.life==shot.target().life()&&prey.hp>0&&!prey.respawning&&prey.teleport==null&&prey.gameplayMode==PlayerRules.Mode.STALKER&&fighterEnemy(faction,prey)&&fighterHost.room(shot.target().id())>0;
        double share=pellets==1?1:pellets*java.util.concurrent.ThreadLocalRandom.current().nextDouble(.25,.7),far=distance(from,to);
        float amount=(float)(weapon.profile().bulletDamage(far,shot.head(),prey.stats,weapon.ammo())*fighters.rules.damage()*share);if(!(amount>0))return;float full=amount;amount=Math.min(amount,(float)(prey.maxHp*fighters.rules.oneShot()));final float hurt=amount;
        PlateShot plate=shot.head()?null:plateShot(weapon.profile().bulletDamage(far,false,Map.of(),weapon.ammo())*fighters.rules.damage()*share*hurt/full,1,weapon.profile(),shot.man().gun().item(),weapon.ammo());
        double length=Math.max(.01,far);double[] impulse=GamePackets.bulletImpulse(new double[]{(to[0]-from[0])/length,(to[1]-from[1])/length,(to[2]-from[2])/length},weapon.profile().damageAt(far));
        String name=Objects.toString(living.name(actor.id()),"");
        visibleDamage(from,to,valid,()->combatBarriers.submit(UUID.randomUUID(),from,to,Math.max(.001f,hurt),valid,()->{
            if(!damage(null,DeathSource.shotBy(name),prey,hurt,from,to,impulse,shot.head(),plate))return;
            stopped(prey,hurt,inventories.catalog().get(shot.man().gun().item()).properties(),weapon.ammo());
            fighterHits++;var load=bulletLoad.computeIfAbsent(character(prey),k->new double[2]);load[0]=pressure(load)+hurt/Math.max(1,prey.maxHp);load[1]=System.nanoTime();
        },contact->{}),0);
    }
    /** The load falls by the allowed share every second. */
    private double pressure(double[] load){return Math.max(0,load[0]-(System.nanoTime()-load[1])/1e9*fighters.rules.damageLimit());}
    private class FighterHost implements Fighters.Host{
        public boolean enemy(String faction,UUID player){return fighterEnemy(faction,player);}
        public void run(String id,World.Vec to){living.run(id,to);}
        public void walk(String id,World.Vec to){living.walk(id,to);}
        public void look(String id,World.Vec at){living.look(id,at);}
        public void aim(String id,boolean on){living.aim(id,on);}
        public java.util.concurrent.CompletableFuture<List<Boolean>> sight(List<szserver.world.MapObstructionAccess.Ray> rays){return fpvMap.visibleRays(rays).thenApply(szserver.world.MapObstructionAccess.Visibility::clear);}
        public double room(UUID player){var load=bulletLoad.get(player);return fighters.rules.damageLimit()-(load==null?0:pressure(load));}
        public void cry(Fighters.Man man,Fighters.Cry cry){
            var gear=fighters.gear(man.faction());if(gear==null)return;
            shout(man.view(),gear.voice(),switch(cry){case SPOTTED->new String[]{"fight_idle_spoted","agressive"};case FIRE->new String[]{"fight_idle_fire","attack"};case RELOAD->new String[]{"fight_idle_reloading","fight_idle_fire"};case HIT->new String[]{"fight_idle_hit","fight_idle_under_attack","hit"};
                case ALLY_DEAD->new String[]{"fight_idle_allydeath"};case SEARCH->new String[]{"search_enemy","idle"};case CALM->new String[]{"after_fight_relax","idle"};});
        }
    }
    /** A player hit or killed one of them. */
    private void fighterHit(Session attacker,World.View victim,boolean killed){
        if(fighters==null||living.fighterFaction(victim.id())==null)return;exposed.put(character(attacker),new long[]{attacker.life,System.nanoTime()-SPARED}); // who shoots is no longer spared
        var men=fighterMen();
        if(killed)fighters.died(new Fighters.Man(victim,point(new double[]{victim.x(),victim.y(),victim.z()}),living.groupOf(victim.id()),living.fighterFaction(victim.id()),null,false),fighterTarget(attacker),men,fighterHost,System.nanoTime());
        else fighters.hurt(victim.id(),fighterTarget(attacker),men,fighterHost,System.nanoTime());
    }
    // events of a snowstorm
    private Fighters frostCrew;private StormEvents stormEvents;
    /** Share of a bite that hurts a Frost Fighter, share of a bullet's damage they do. Our choice. */
    private static final double FROST_HURT=.15,FROST_SHOT=.5;
    private void prepareStormEvents(){
        if(storm==null||worldLoot==null)return;
        try{
            var places=StormEvents.read(NyRewards.resource("storm-places.txt"),at->worldLoot.locationKey(at.x(),at.z()));
            stormEvents=new StormEvents(places,StormEvents.objects(NyRewards.resource("storm-objects.txt")),new StormHost(),new Random());
            loot.press=(viewer,id)->{Session s=(Session)viewer;return s.pos!=null&&s.hp>0&&stormEvents.press(id,point(s.pos),System.currentTimeMillis());};
            living.storms(stormEvents.dens());living.reloaded=stormEvents::stop;living.taken=stormEvents::taken;
        }catch(java.io.FileNotFoundException none){ // an edition without the event data
        }catch(java.io.IOException|RuntimeException broken){System.err.println("[storm events] "+broken);}
    }
    private void advanceStormEvents(){if(stormEvents!=null&&loot!=null)stormEvents.tick(System.currentTimeMillis(),storm.active()&&storm.phase()==Snowstorm.Phase.ACTIVE);}
    private List<WorldEvents.Site> eventSites(){var all=living.sites();if(stormEvents!=null)all.addAll(stormEvents.sites());return all;}
    private final class StormHost implements StormEvents.Host{
        public List<StormEvents.Player> players(){return sessions.values().stream().filter(s->s.ready&&s.hp>0&&!s.respawning&&s.teleport==null&&s.pos!=null).map(s->new StormEvents.Player(character(s),point(s.pos))).toList();}
        public String location(World.Vec at){return worldLoot.locationKey(at.x(),at.z());}
        public boolean free(World.Vec at){return living.free(at);}
        public void den(String id,boolean on){living.stormDen(id,on);}
        public void spawn(String event,String species,World.Vec at,double min,double max,int count){living.eventSpawn(event,species,at,min,max,count);}
        public int alive(String event,boolean fighters){return living.eventAlive(event,fighters);}
        public void bait(String event,World.Vec at){living.bait(event,at);}
        public void end(String event){living.eventEnd(event);}
        public void show(szserver.world.LootMapIndex.Spot object){loot.showProp(object);}
        public void hide(szserver.world.LootMapIndex.Spot object){loot.hideProp(object);}
        public void ice(World.Vec at,double radius,float damage){
            double[] centre={at.x(),at.y()+.5,at.z()};
            for(Session s:readySessions())if(s.hp>0&&!s.respawning&&s.teleport==null&&s.gameplayMode==PlayerRules.Mode.STALKER&&Math.hypot(Math.hypot(s.pos[0]-at.x(),s.pos[2]-at.z()),s.pos[1]-at.y())<=radius)
                if(damage(null,DeathSource.anomaly("electra",""),s,damage,centre,s.pos,new double[3],false))react(s,"ELECTROSHOCK");
        }
        public void won(StormEvents.Place place,int kills){living.finished(new WorldCamps.Den(place.id(),StormEvents.title(place.kind()),WorldCamps.Kind.MUTANT,"boar",place.at(),1,1,"",false,WorldCamps.STORM),kills);}
        public void tell(World.Vec at,String title,String text){
            byte[] note=NativeSocialPackets.notification(new Notices.Notice(title,text,"outpost",null,0x4FC3E8),System.currentTimeMillis());
            for(Session s:readySessions())if(Math.hypot(s.pos[0]-at.x(),s.pos[2]-at.z())<=150)enqueueOrRetire(s,note);
        }
        public String species(String location,java.util.random.RandomGenerator random){var all=WorldLoot.step(location)>=5?List.of("snork","boar","dog"):List.of("dog","boar","flesh");return all.get(random.nextInt(all.size()));}
    }
    /** A creature bites a Frost Fighter or the heater. */
    private void biteOther(HordeCombat.Strike strike){
        var actor=strike.actor();UUID id=strike.target().id();float amount=(float)(livingCombat.profile(actor.id()).damage(actor.stats(),Map.of())*living.force(actor.id()));String event=living.baited(id);
        if(event!=null){if(stormEvents!=null)stormEvents.bite(event,amount,System.currentTimeMillis());return;}
        for(var v:world.snapshot().entities())if(v.id().equals(id.toString())&&v.health()>0&&StormEvents.FROST.equals(living.fighterFaction(v.id()))){damageBot(null,v,(float)(amount*FROST_HURT),false);return;}
    }
    private final Fighters.Host frostHost=new FighterHost(){
        public boolean enemy(String faction,UUID target){return true;}
        public double room(UUID target){return 1;}
    };
    private void advanceFrostCrew(List<World.View> actors,long now){
        if(frostCrew==null||stormEvents==null)return;var men=living.men(actors,id->{var w=fighterWeapon(id);return w==null?null:w.gun();},true);
        var targets=new ArrayList<Fighters.Target>();var views=new HashMap<UUID,World.View>();
        if(!men.isEmpty())for(var v:actors)if(v.health()>0&&living.stormMob(v.id())){UUID id=UUID.fromString(v.id());views.put(id,v);targets.add(new Fighters.Target(id,new World.Vec(v.x(),v.y(),v.z()),.8,false,false,false,0));}
        for(var shot:frostCrew.advance(men,targets,frostHost,now)){
            fighterShot(shot);var prey=views.get(shot.target().id());var weapon=fighterWeapon(shot.man().gun().item());if(!shot.hit()||prey==null||weapon==null)continue;
            damageBot(null,prey,(float)(weapon.profile().damageAt(distance(shot.from(),shot.to()))*Math.max(1,shot.man().gun().pellets()*.5)*FROST_SHOT),false);
        }
    }
    private int meleeSwing(World.View actor){int swing=hordeCombat.swing(actor);return swing!=0?swing:livingCombat.swing(actor);}
    /** Chance that a mutant bite causes bleeding. */
    private static final double MUTANT_BLEED_CHANCE=.5;private long wounds;
    /** Bleeding points = damage after armour / (vitality / 100) * 20 * (1 - protection / 100), at most 1500.
        The sickness engine removes 10 per second and deals damage above 300. */
    private void bleed(Session s,float damage,String monster){
        if(s.hp<=0||java.util.concurrent.ThreadLocalRandom.current().nextDouble()>=MUTANT_BLEED_CHANCE)return;
        var next=sicknessRules.wound("BLEEDING",s.sickness.states().getOrDefault("BLEEDING",sicknessRules.empty("BLEEDING")),s.stats,damage/Math.max(.1f,s.maxHp/100f));
        var all=new TreeMap<>(s.sickness.states());if(next.power()<=0||next.equals(all.put("BLEEDING",next)))return;
        wounds++;s.bittenBy=monster;s.sickness=new SicknessState(System.currentTimeMillis(),all);refreshStats(s);savePlayerState(s);
    }
    private void meleeStrikes(List<HordeCombat.Strike> strikes,boolean horde){
        for(var strike:strikes){
            var victim=sessions.values().stream().filter(p->p.ready&&character(p).equals(strike.target().id())).findFirst().orElse(null);if(victim==null){if(!horde)biteOther(strike);continue;}
            if(!horde&&strike.sequence()%2==0&&"zombie".equals(living.kind(strike.actor().id())))shout(strike.actor(),"zombie","attack");
            var actor=strike.actor();double[] from={actor.x(),actor.y()+1,actor.z()},to=CharacterScale.closestPoint(from,victim.pos,victim.posture.locomotion(),victim.characterScale);
            if(distance(from,to)<.05)to[1]+=.1; // standing inside each other
            java.util.function.BooleanSupplier valid=()->hordeVictimLive(actor,strike.target(),victim,horde);var attack=(horde?hordeCombat:livingCombat).profile(actor.id());var mob=szserver.client.MobVisuals.species(actor.id());var monster=mob==null?DeathSource.ZOMBIE:DeathSource.mob(mob.name());
            UUID request=UUID.nameUUIDFromBytes((actor.id()+":"+actor.incarnation()+":"+strike.sequence()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            visibleDamage(from,to,valid,()->combatBarriers.submit(request,from,to,Math.max(.001f,attack.damage(actor.stats(),Map.of())),valid,()->{float hurt=(float)(attack.damage(actor.stats(),victim.stats)*(horde?1:living.force(actor.id())));
                if(damage(null,monster,victim,hurt,from,to,new double[3],false)&&mob!=null){bleed(victim,hurt,mob.name());if(living!=null)living.bit(actor.id());}},contact->{}),0);
        }
    }
    private boolean grenadeUserAllowed(Session s){return s.ready&&s.hp>0&&!s.respawning&&s.teleport==null&&!piloting(s)&&s.gameplayMode==PlayerRules.Mode.STALKER;}
    private ItemStack equippedThrowable(Session s,int hand){
        return GrenadeUse.equipped(inventory(s).at(new Inventory.Address(0,hand,0)),hand,defaultBolt);
    }
    private boolean grenadeUseValid(Session s,GrenadeUse.Held held){return grenadeUserAllowed(s)&&held.valid(equippedThrowable(s,held.mode()==0?held.hand():HandPackets.GRENADE),s.life,s.handContainer,s.holstered);}
    private void grenadeStart(Session s,int mode){
        // OVERLAP_GRENADE is a native contextual override slot, not equipment4.
        if(mode==2||!grenadeUserAllowed(s)||inventories.busy(character(s))||grenadeBridge.busy(character(s))||thrownGrenades.size()>=szserver.world.Grenades.LIMIT||mode==0&&(s.handContainer!=4&&s.handContainer!=10||s.holstered)){grenadeDenied++;return;}
        int slot=mode==0?s.handContainer:4;
        ItemStack item=equippedThrowable(s,slot);
        if(item!=null&&inventories.explosives().containsKey(item.id())&&inventories.explosives().get(item.id()).strength()>0&&quietZone(s)){grenadeDenied++;return;}
        GrenadeUse.Rules rules=item==null?null:(slot==HandPackets.BOLT?boltRules:grenadeUseRules).get(item.id());
        long now=System.nanoTime();
        if(rules==null||!rules.handUse()||s.handOverride!=null||!s.grenadeUse.start(item,rules,mode,s.life,s.handContainer,s.holstered,now)){grenadeDenied++;return;}
        if(mode!=0)visualHand(s,slot,now+Math.max(20,rules.prepareTicks())*50_000_000L);
        weaponVisualAction(s,item.id(),PlayerAnimationPackets.Action.THROW_PREPARE);
    }
    private void grenadeThrow(Session s,GrenadePackets.Throw request){
        GrenadeUse.Held held=s.grenadeUse.held();
        if(held==null||!grenadeUseValid(s,held)||request.prediction()!=-1&&request.prediction()<=s.grenadePrediction){s.grenadeUse.cancel();grenadeDenied++;return;}
        long now=System.nanoTime();int elapsed=held.elapsed(now);
        if(request.charge()<1||request.charge()>held.rules().throwTicks()||elapsed<Math.max(0,held.rules().prepareTicks()-2)){s.grenadeUse.cancel();grenadeDenied++;grenadePrepareDenied++;return;}
        endProtection(s);s.grenadeUse.take();boolean inHand=held.rules().expired(elapsed);
        if(request.prediction()!=-1)s.grenadePrediction=request.prediction();
        if(held.mode()==0&&held.hand()==10){throwBolt(s,held.item(),request);return;}
        submitGrenade(s,held,request,elapsed,inHand);
    }
    private void vrBolt(Session s,VrBoltIntent intent){
        long now=System.nanoTime();
        if(!grenadeUserAllowed(s)||now<s.nextVrBolt||s.handOverride!=null||s.grenadeUse.held()!=null||inventories.busy(character(s)))return;
        var item=equippedThrowable(s,HandPackets.BOLT);
        var rules=item==null?null:boltRules.get(item.id());
        if(rules==null||!rules.handUse())return;
        s.nextVrBolt=now+Math.max(7,rules.prepareTicks()+rules.throwTicks())*50_000_000L;
        visualHand(s,HandPackets.BOLT,now+350_000_000L);
        throwBolt(s,item,new GrenadePackets.Throw(1,-1,intent.yaw(),intent.pitch()),intent.strength());
    }

    private void throwBolt(Session s,ItemStack item,GrenadePackets.Throw request){
        throwBolt(s,item,request,1);
    }

    private void throwBolt(Session s,ItemStack item,GrenadePackets.Throw request,float strength){
        long life=s.life;
        var origin=GrenadePackets.origin(CharacterScale.eye(s.pos,s.posture.locomotion(),s.characterScale),request.yaw(),request.pitch());
        inventories.boltProjectile(item,s.velocity[0],s.velocity[2],request.yaw(),request.pitch(),profile->{
            if(sessions.get(s.address)!=s||s.life!=life)return;
            var velocity=profile.velocity();
            if(!worldItems.throwBolt(character(s),s.incarnation,item,origin,new World.Vec(velocity.x()*strength,velocity.y()*strength,velocity.z()*strength),request.prediction(),
                    System.currentTimeMillis(),profile))itemFailures++;
            else{
                boltThrows++;
                if((s.handContainer==HandPackets.BOLT&&!s.holstered)||s.visualHand==HandPackets.BOLT)
                    weaponVisualAction(s,item.id(),PlayerAnimationPackets.Action.THROW_FINISH);
            }
        },error->{itemFailures++;lastItemFailure=error;});
    }
    private void advanceGrenadeUses(long now){
        for(Session s:List.copyOf(sessions.values())){GrenadeUse.Held held=s.grenadeUse.held();if(held==null)continue;
            if(!grenadeUseValid(s,held)){s.grenadeUse.cancel();grenadeUseCanceled++;continue;}
            int elapsed=held.elapsed(now);if(held.rules().expired(elapsed)&&!inventories.busy(character(s))&&!grenadeBridge.busy(character(s))){s.grenadeUse.take();submitGrenade(s,held,new GrenadePackets.Throw(0,-1,s.yaw,s.pitch),elapsed,true);}
        }
    }
    private void submitGrenade(Session s,GrenadeUse.Held held,GrenadePackets.Throw request,int elapsed,boolean inHand){
        var profile=grenadeProfiles.get(held.item().id());World.Vec origin=GrenadePackets.origin(CharacterScale.eye(s.pos,s.posture.locomotion(),s.characterScale),inHand?s.yaw:request.yaw(),inHand?s.pitch:request.pitch());
        var base=profile.flight();var flight=new szserver.world.Grenades.Flight(inHand?1:held.rules().remaining(profile.lifetime(),elapsed),base.gravity(),base.restitution(),base.friction(),base.drag());
        var operation=new ThrownGrenade(s,character(s),s.grant.name(),areaActor(s),inHand?-1:request.prediction(),profile);
        grenadeBridge.throwItem(character(s),s.grant.name(),new Inventory.Address(0,4,0),flight,origin,inHand?new World.Vec(0,0,0):profile.velocity(request),inHand,operation.context,id->{publishGrenadeLaunch(id,operation,held.item().id(),origin,inHand?new World.Vec(0,0,0):profile.velocity(request));grenadeThrows++;if(inHand)grenadeHeldExplosions++;if(sessions.get(s.address)==s){
                if(!inHand){
                    long until=System.nanoTime()+Math.max(10,held.rules().throwTicks())*50_000_000L;
                    visualHand(s,HandPackets.GRENADE,until);
                    weaponVisualAction(s,held.item().id(),PlayerAnimationPackets.Action.THROW_FINISH);
                }
                inventorySnapshot(s,0);
                refreshWeapon(s,()->{
                    enqueue(s,0,GamePackets.attributes(tick,0,equipment(s)));
                    syncLoadoutHand(s);
                    if(inHand)syncRemoteEquipment(s);
                });
            }},error->{grenadeDenied++;if(sessions.get(s.address)==s){inventorySnapshot(s,0);enqueueOrRetire(s,GamePackets.chat(error));}});
    }
    /** Spawn at the muzzle immediately after activation; waiting for the first saved flight batch hides short flights. */
    private void publishGrenadeLaunch(UUID id,ThrownGrenade state,int item,World.Vec origin,World.Vec velocity){
        thrownGrenades.put(id,state);state.entity=entityIds.actor();
        for(Session viewer:List.copyOf(sessions.values()))if(viewer.ready){double dx=viewer.pos[0]-origin.x(),dz=viewer.pos[2]-origin.z();if(dx*dx+dz*dz>128*128)continue;
            Recipient key=new Recipient(viewer.address,viewer.incarnation);state.recipients.add(key);
            byte[] prediction=viewer==state.owner?GrenadePackets.prediction(state.entity,state.prediction):new byte[0];
            enqueueOrRetire(viewer,Wire.concat(GrenadePackets.spawn(state.entity,item,origin,state.profile,velocity),prediction,GrenadePackets.update(state.entity,origin,velocity,tick,item)));
            // Accepted durable shot must not wait for the next 20 Hz replication flush.
            if(sessions.get(viewer.address)==viewer)try{flush(viewer,System.nanoTime());}catch(IOException failed){remove(viewer);}
        }
    }
    private void pollGrenades(){
        if(grenadeAck!=null){if(!grenadeAck.isDone())return;try{grenadeAck.join();}catch(CompletionException error){grenadePollErrors++;}grenadeAck=null;}
        if(grenadePoll!=null||grenadeSave!=null||thrownGrenades.isEmpty())return;
        List<GrenadeTarget> targets=new ArrayList<>();for(Session p:sessions.values())if(p.ready&&p.hp>0)targets.add(new GrenadeTarget(p,p.life,null,null,p.pos.clone(),p.stats,CharacterScale.height(p.posture.locomotion(),p.characterScale)));
        for(var clone:clones.all())if(clone.health>0)targets.add(new GrenadeTarget(null,0,clone,null,clone.state.position.clone(),clone.state.stats,CharacterScale.height(clone.state.locomotion,clone.state.scale)));
        for(var bot:world.snapshot().entities())if(bot.health()>0)targets.add(new GrenadeTarget(null,0,null,bot,new double[]{bot.x(),bot.y(),bot.z()},bot.stats(),Math.max(.3,bot.body().yy()-bot.body().y())));
        grenadePoll=world.submit(w->{List<GrenadeBlast> blasts=new ArrayList<>();for(var event:w.grenades().explosions().stream().limit(4).toList()){List<GrenadeTarget> visible=new ArrayList<>();for(var target:targets)if(grenadeDamage(event.profile(),event.position(),target.position(),target.stats())>0)visible.add(target);blasts.add(new GrenadeBlast(event,List.copyOf(visible)));}return new GrenadeBatch(w.grenades().views(),List.copyOf(blasts),w.grenades().saved());}).thenCompose(this::grenadeVisibility);
    }
    private CompletableFuture<GrenadeBatch> grenadeVisibility(GrenadeBatch batch){
        List<szserver.world.MapObstructionAccess.Ray> rays=new ArrayList<>();
        for(var blast:batch.blasts())for(var target:blast.visible())rays.add(new szserver.world.MapObstructionAccess.Ray(blast.event().position(),new World.Vec(target.position()[0],target.position()[1]+Math.min(.9,target.height()*.5),target.position()[2])));
        if(rays.isEmpty())return CompletableFuture.completedFuture(batch);
        return fpvMap.visibleRays(rays).thenApply(result->{List<GrenadeBlast> filtered=new ArrayList<>();int index=0;
            for(var blast:batch.blasts()){List<GrenadeTarget> clear=new ArrayList<>();for(var target:blast.visible())if(result.clear().get(index++))clear.add(target);filtered.add(new GrenadeBlast(blast.event(),List.copyOf(clear)));}
            return new GrenadeBatch(batch.views(),List.copyOf(filtered),batch.saved(),result.authorization());});
    }
    private void advanceGrenades(){
        if(grenadeSave==null){
            if(grenadePoll==null||!grenadePoll.isDone())return;var future=grenadePoll;grenadePoll=null;
            try{grenadeDelivery=future.join();if(grenadeDelivery.geometry()!=null)grenadeDelivery.geometry().checkCurrent();}catch(CompletionException|IllegalArgumentException failure){grenadePollErrors++;return;}
            long wall=System.currentTimeMillis();pendingPulseSources=samplePulseTargets(grenadeDelivery,wall);Map<UUID,Set<UUID>> targets=new HashMap<>();Map<UUID,Map<UUID,UUID>> revives=new HashMap<>();pendingPulseSources.forEach((id,source)->{if(source.pulseTargets()!=null)targets.put(id,source.pulseTargets());if(source.reviveTargets()!=null)revives.put(id,source.reviveTargets());});grenadeSave=grenadeCompletion.save(grenadeDelivery.saved(),grenadeDelivery.blasts().stream().map(b->b.event().id()).toList(),wall,targets,revives);
        }
        if(!grenadeSave.isDone())return;
        try{grenadeSave.join();}catch(CompletionException failure){grenadePollErrors++;throw new IllegalStateException("grenade_outbox_save_failed",failure);}
        GrenadeBatch batch=grenadeDelivery;grenadeSave=null;grenadeDelivery=null;pendingPulseSources=Map.of();
        for(var view:batch.views()){
            if(!view.stage().equals("flying"))continue;ThrownGrenade state=thrownGrenades.get(view.id());if(state==null)continue;if(state.entity==0)state.entity=entityIds.actor();
            for(Session viewer:List.copyOf(sessions.values()))if(viewer.ready){Recipient key=new Recipient(viewer.address,viewer.incarnation);double dx=viewer.pos[0]-view.position().x(),dz=viewer.pos[2]-view.position().z();boolean nearby=dx*dx+dz*dz<=128*128;
                if(nearby){if(state.recipients.add(key)){enqueueOrRetire(viewer,GrenadePackets.spawn(state.entity,view.item(),view.position(),state.profile,view.velocity()));if(viewer==state.owner)enqueueOrRetire(viewer,GrenadePackets.prediction(state.entity,state.prediction));}if(sessions.get(viewer.address)==viewer)enqueueOrRetire(viewer,GrenadePackets.update(state.entity,view.position(),view.velocity(),tick,view.item()));}
                else if(state.recipients.remove(key))enqueueOrRetire(viewer,GrenadePackets.remove(state.entity));
            }
        }
        for(var blast:batch.blasts()){
            var event=blast.event();ThrownGrenade state=thrownGrenades.remove(event.id());if(state==null)continue;grenadeExplosions++;
            damageSceneBlast(event.position(),event.profile());
            double[] origin={event.position().x(),event.position().y(),event.position().z()};
            for(var target:blast.visible()){
                if(target.player()!=null&&!grenadeSelected(state,event.profile().item(),target.player()))continue;
                float amount=grenadeDamage(event.profile(),event.position(),target.position(),target.stats());if(amount<=0)continue;
                double[] end={target.position()[0],target.position()[1]+.9,target.position()[2]};
                combatBarriers.submit(event.id(),origin,end,contact->{double[] closest=grenadeAreaScenes.closestShieldPoint(contact,origin);closest[1]-=.9;return Math.max(.001,grenadeDamage(event.profile(),event.position(),closest,Map.of()));},
                    ()->grenadeTargetLive(target),()->{
                        if(target.player()!=null){
                            Session attacker=grenadeAttacker(state);
                            var owner=liveAreaOwner(state.character);
                            if(damage(attacker,DeathSource.EXPLOSION.lethal(GrenadePackets.centre(event.profile(),event.position(),target.position())),state.name,owner==null?state.context:owner,target.player(),amount,origin,null,new double[3],false))grenadeHits++;
                        }
                        else if(target.cloneTarget()!=null){damageClone(grenadeAttacker(state),state.name,target.cloneTarget(),amount,origin,new double[3],false);grenadeHits++;}
                        else {damageBot(grenadeAttacker(state),target.bot(),amount,false);grenadeHits++;}
                    },contact->{});
            }
            byte[] fx=Wire.dynamic("1155277618",event.profile().presentation(origin[0],origin[1],origin[2]));
            for(Session viewer:List.copyOf(sessions.values()))if(viewer.ready){Recipient key=new Recipient(viewer.address,viewer.incarnation);boolean observed=state.recipients.contains(key);double dx=viewer.pos[0]-origin[0],dz=viewer.pos[2]-origin[2];if(observed||viewer==state.owner||dx*dx+dz*dz<=256*256){if(observed&&state.entity!=0)enqueueOrRetire(viewer,GrenadePackets.remove(state.entity));if(sessions.get(viewer.address)==viewer)enqueueOrRetire(viewer,fx);}}
            if(state.entity!=0)entityIds.release(state.entity);
        }
        if(!batch.blasts().isEmpty())grenadeAck=world.submit(w->{for(var blast:batch.blasts())w.grenades().acknowledge(blast.event().id());return true;});
    }
    private Map<UUID,GrenadeAreaStore.Activation> samplePulseTargets(GrenadeBatch batch,long wall){
        Map<UUID,GrenadeReceipt> receipts=new HashMap<>();grenadeOutbox.states().forEach(state->receipts.put(state.receipt().projectile(),state.receipt()));Map<UUID,GrenadeAreaStore.Activation> out=new HashMap<>();
        for(var blast:batch.blasts()){var receipt=receipts.get(blast.event().id());if(receipt==null)continue;boolean pulse=GrenadeAreaScenes.pulse(receipt.areas()),revive=GrenadeAreaScenes.supportUltimate(receipt.areas());if(!pulse&&!revive)continue;var source=new GrenadeAreaStore.Activation(receipt.projectile(),receipt.character(),receipt.name(),receipt.item(),blast.event().position(),wall,receipt.areas(),receipt.ownerContext());Set<UUID> targets=new HashSet<>();Map<UUID,UUID> deaths=new HashMap<>();
            for(Session target:sessions.values())if(target.ready&&!target.respawning&&target.teleport==null&&target.gameplayMode==PlayerRules.Mode.STALKER&&!AreaExposure.select(grenadeAreaScenes.pulseContacts(List.of(source),target.pos,CharacterScale.height(target.posture.locomotion(),target.characterScale),wall),areaRelations,areaActor(target),this::liveAreaOwner,AreaRelations.Mode.DEFAULT).isEmpty()){
                if(pulse&&target.hp>0)targets.add(character(target));if(revive&&target.hp==0&&target.grenadeDeath!=null)deaths.put(character(target),target.grenadeDeath);
            }
            out.put(source.projectile(),new GrenadeAreaStore.Activation(source.projectile(),source.character(),source.owner(),source.item(),source.position(),source.started(),source.profiles(),source.ownerContext(),pulse?targets:null,revive?deaths:null));
        }return Map.copyOf(out);
    }
    private record PulseScope(Set<UUID> live,Set<UUID> eligible){}
    private PulseScope pulseScope(UUID target){Map<UUID,GrenadeAreaStore.Activation> sources=new HashMap<>(grenadeOutbox.pulses());sources.putAll(pendingPulseSources);grenadeAreas.states().forEach(source->sources.put(source.projectile(),source));Set<UUID> eligible=new HashSet<>();sources.values().stream().filter(source->source.pulseTargets()!=null&&source.pulseTargets().contains(target)).forEach(source->eligible.add(source.projectile()));return new PulseScope(Set.copyOf(sources.keySet()),Set.copyOf(eligible));}
    private void advanceGrenadeAreas(){
        combatBarriers.advance();advanceShieldShots();long now=System.currentTimeMillis(),monotonic=System.nanoTime();
        // Short native pulse scenes last only 101 ms: draining a published activation or a
        // completed formatting future must not wait for another 50 ms publication slot.
        boolean fresh=grenadeAreas.states().stream().filter(a->grenadeAreaScenes.visible(a.item())).flatMap(a->GrenadeAreaComponents.all(a).stream()).anyMatch(a->a.active(now)&&!areaScenes.containsKey(a.identity()));
        boolean prepared=areaScenes.values().stream().anyMatch(a->a.prepared!=null&&a.prepared.isDone());
        if(monotonic>=areaSceneAt||fresh||prepared){areaSceneAt=monotonic+50_000_000L;publishGrenadeAreas(now);}
        // Admit durable pulse work as soon as activation is published, including between game ticks.
        // Waiting only for effectTick can consume the entire native 101 ms thunder lifetime.
        if(grenadeAreas.states().stream().anyMatch(a->a.pulseTargets()!=null&&now<a.until()))for(Session target:List.copyOf(sessions.values()))if(target.ready)applyPulseEffects(target,now);
        advanceRevives(now);
        if(grenadeAreaExpiry!=null){if(!grenadeAreaExpiry.isDone())return;try{grenadeAreaExpiry.join();}catch(CompletionException error){throw new IllegalStateException("grenade_area_expiry_failed",error);}grenadeAreaExpiry=null;}
        if(now<grenadeAreaExpireAt||grenadeAreas.states().isEmpty())return;
        grenadeAreaExpireAt=now+500;grenadeAreaExpiry=grenadeAreas.expire(now);
    }
    private void publishGrenadeAreas(long now){
        Set<UUID> live=new HashSet<>();for(var activation:grenadeAreas.states())for(var component:GrenadeAreaComponents.all(activation))if(grenadeAreaScenes.visible(activation.item())&&component.active(now)){
            live.add(component.identity());AreaScene state=areaScenes.get(component.identity());if(state==null){if(nextAreaHandle>=-1)throw new IllegalStateException("grenade_area_scene_id_exhausted");state=new AreaScene(activation,component.index(),nextAreaHandle++);areaScenes.put(component.identity(),state);}
            float fraction=component.profile().shield()>0?grenadeAreas.shieldRemaining(activation.projectile())/component.profile().shield():1;
            if(fraction<=0)continue;
            if(state.prepared==null&&(state.scene==null||state.fraction!=fraction)){state.fraction=fraction;state.prepared=grenadeAreaScenes.prepare(state.activation,state.index,state.handle,fraction);}
            if(state.prepared!=null&&state.prepared.isDone())try{var updated=state.prepared.join();state.prepared=null;if(state.scene!=null){for(Session viewer:List.copyOf(sessions.values()))if(viewer.ready&&state.recipients.containsKey(new Recipient(viewer.address,viewer.incarnation))){enqueueOrRetire(viewer,GrenadeAreaPackets.remove(state.handle));areaSceneRemovals++;}state.recipients.clear();}state.scene=updated;}catch(CompletionException error){if(error.getCause() instanceof RejectedExecutionException){state.prepared=null;state.fraction=Float.NaN;}else throw new IllegalStateException("grenade_area_scene_prepare_failed",error);}

        }
        for(var entry:new ArrayList<>(areaScenes.entrySet()))if(!live.contains(entry.getKey())){
            AreaScene state=entry.getValue();for(Session viewer:List.copyOf(sessions.values()))if(viewer.ready&&state.recipients.containsKey(new Recipient(viewer.address,viewer.incarnation))){enqueueOrRetire(viewer,GrenadeAreaPackets.remove(state.handle));areaSceneRemovals++;}
            if(state.prepared!=null)state.prepared.cancel(false);areaScenes.remove(entry.getKey());
        }
        int budget=32;for(AreaScene state:areaScenes.values())if(state.scene!=null)for(Session viewer:List.copyOf(sessions.values()))if(viewer.ready&&viewer.teleport==null){
            Recipient recipient=new Recipient(viewer.address,viewer.incarnation);double dx=viewer.pos[0]-state.activation.position().x(),dz=viewer.pos[2]-state.activation.position().z();
            int owner=areaOwnerEntity(state.activation.character(),viewer);Integer sentOwner=state.recipients.get(recipient);if((sentOwner==null||state.scene.targeted()&&sentOwner!=owner)&&dx*dx+dz*dz<=256*256&&viewer.lanes[0].queued.size()<128){if(budget--==0)return;if(sentOwner!=null){enqueueOrRetire(viewer,GrenadeAreaPackets.remove(state.handle));areaSceneRemovals++;}state.recipients.put(recipient,owner);enqueueOrRetire(viewer,GrenadeAreaScenes.spawnFor(state.scene,owner));areaSceneSpawns++;}
        }
    }
    private AreaRelations.Actor areaActor(Session s){return areaRelations.actor(character(s),s.faction,squads.id(s.incarnation));}
    private Map<Integer,byte[]> playerRelations(Session s){
        var attributes=Factions.attributes(s.faction);
        if(s.cardAttribute!=null)attributes.put(235,s.cardAttribute);
        attributes.put(Factions.PARTY_ATTRIBUTE,Factions.partyAttribute(squads.id(s.incarnation)));
        return attributes;
    }
    private AreaRelations.Actor liveAreaOwner(UUID id){for(Session s:sessions.values())if(s.ready&&id.equals(character(s)))return areaActor(s);return null;}
    private int areaOwnerEntity(UUID id,Session viewer){for(Session s:sessions.values())if(s.ready&&id.equals(character(s)))return s==viewer?0:s.entity;return -1;}
    private boolean grenadeSelected(ThrownGrenade state,int item,Session target){var areas=enabledAreaProfiles.get(item);if(areas==null||areas.isEmpty())return true;var owner=liveAreaOwner(state.character);return areaRelations.selected(areas.get(0).target(),owner==null?state.context:owner,areaActor(target),AreaRelations.Mode.DEFAULT);}
    private float grenadeDamage(ExplosiveProfile profile,World.Vec origin,double[] feet,Map<String,Float> stats){var rules=blastRules.get(profile.item());if(rules==null||rules.playerReduction()!=0)return GrenadePackets.damage(profile,origin,feet,stats);return GrenadePackets.damageChannels(profile,rules,origin,feet,stats).total();}
    private Session grenadeAttacker(ThrownGrenade state){for(Session player:sessions.values())if(player.ready&&state.character.equals(character(player))&&player.gameplayMode==PlayerRules.Mode.STALKER)return player;return null;}
    private static double fpvDistance(FpvPackets.Vector a,FpvPackets.Vector b){double x=(double)a.x()-b.x(),y=(double)a.y()-b.y(),z=(double)a.z()-b.z();return x*x+y*y+z*z;}
    private void nativeBlockBatch(Session s,NativeBlockPackets.Batch batch){
        if(!mayEdit(s)||s.teleport!=null||s.blockSaves.size()>=8){nativeBlockDenied++;for(var delta:batch.deltas())if(NativeBlockPackets.reachable(s.pos,delta.position()))repairNativeBlock(s,delta.position());return;}
        int proposed=batch.deltas().size();List<World.Block> rejectedPoints=batch.deltas().stream().map(NativeBlockPackets.Delta::position).filter(p->NativeBlockPackets.reachable(s.pos,p)).toList();s.blockSaves.addLast(nativeBlocks.mutate(character(s),batch,s.pos).handle((result,error)->error==null?result:new NativeBlockAccess.Outcome(0,0,proposed,rejectedPoints)));
    }
    private void nativeDestroy(Session s,byte[] body)throws IOException{World.Block p=NativeBlockPackets.target(body,true);if(!mayEdit(s)||s.teleport!=null||s.respawning||s.blockSaves.size()>=8){nativeBlockDenied++;if(NativeBlockPackets.reachable(s.pos,p))repairNativeBlock(s,p);return;}boolean reachable=NativeBlockPackets.reachable(s.pos,p);s.blockSaves.addLast(nativeBlocks.destroy(character(s),p,s.pos).handle((result,error)->error==null?result:new NativeBlockAccess.Outcome(0,0,1,reachable?List.of(p):List.of())));}
    private boolean streamNativeRepair(Session s){
        while(!s.blockSaves.isEmpty()&&s.blockSaves.peekFirst().isDone()){try{var result=s.blockSaves.removeFirst().join();nativeBlockDenied+=result.rejected();for(var p:result.repairs())repairNativeBlock(s,p);}catch(CompletionException error){nativeBlockFailed++;}}
        if(s.blockRepairs.isEmpty())return true;Lane lane=s.lanes[1];if(lane.queued.size()>32||lane.sent.size()>32)return false;
        var entry=s.blockRepairs.entrySet().iterator().next();long key=entry.getKey();BlockRepair repair=entry.getValue();int x=(int)(key>>32),z=(int)key;
        if(Math.abs((long)x-(int)Math.floor(s.pos[0]/16))>8||Math.abs((long)z-(int)Math.floor(s.pos[2]/16))>8){s.blockRepairs.remove(key);return true;}
        if(repair.future==null){repair.future=nativeBlocks.repair(new ArrayList<>(repair.points));return false;}
        if(!repair.future.isDone())return false;NativeBlockAccess.Repair ready;try{ready=repair.future.join();}catch(CompletionException error){nativeBlockFailed++;s.blockRepairs.remove(key);return true;}
        if(ready.chunk()==null){
            if(s.chunkRevisions.getOrDefault(key,0L)>ready.revision()){repair.future=null;return false;}int fragments=0;for(byte[] frame:ready.blocks())fragments+=(frame.length+FRAGMENT-1)/FRAGMENT;if(lane.queued.size()+fragments>MAX_QUEUE)return false;
            for(byte[] frame:ready.blocks())enqueue(s,1,frame);if(s.deltaChunk==key)s.deltas=null;s.blockRepairs.remove(key);nativeBlockRepairs++;return false;
        }
        if(ready.chunk().revision()!=terrainProjection.version(x,z)){repair.future=null;return false;}
        int fragments=(ready.chunk().frame().length+FRAGMENT-1)/FRAGMENT;for(byte[] frame:ready.blocks())fragments+=(frame.length+FRAGMENT-1)/FRAGMENT;
        if(lane.queued.size()+fragments>MAX_QUEUE)return false;for(byte[] frame:ready.blocks())enqueue(s,1,frame);enqueue(s,1,ready.chunk().frame());s.chunkRevisions.put(key,ready.chunk().revision());s.chunks.add(key);s.chunkShownAt.putIfAbsent(key,System.nanoTime());s.window.delivered(key);if(loot!=null)loot.chunkShown(s,key);s.pendingChunks.remove(key);s.cachedRequests.remove(key);s.deliveries.record(key,ready.chunk().nativeRevision(),ready.chunk().revision(),System.nanoTime());if(s.deltaChunk==key)s.deltas=null;
        s.completeTiles=ready.chunk().completeFrameCount()>0?ready.chunk():null;s.completeTileAt=0;streamCompleteTiles(s);s.blockRepairs.remove(key);nativeBlockRepairs++;return false;
    }
    private void beginWorldJoin(Session s,LocalAccounts.Grant grant,UUID protocol){
        if(sessions.get(s.address)!=s)return;
        if(s.authenticationOrder==0){s.authenticationOrder=Math.incrementExact(authenticationOrder);authenticationOrder=s.authenticationOrder;}
        pruneCharacterSessions(s.authenticationOrder);
        if(!characterSessions.accept(grant.characterId(),s.authenticationOrder,s)){remove(s,"stale_character_authentication");return;}
        s.grant=grant;s.locationProtocol=protocol;
        // Ownership is settled before either account or inventory preparation can complete.
        for(Session other:new ArrayList<>(sessions.values()))if(other!=s&&other.grant!=null&&other.grant.characterId().equals(grant.characterId()))remove(other,"character_replaced");
        s.accountPreparation=accounts.prepareCharacterCheck(grant.characterId());
    }
    private void pruneCharacterSessions(long candidateOrder){long minimum=candidateOrder;for(Session pending:sessions.values())if(pending.authentication!=null&&pending.authenticationOrder>0)minimum=Math.min(minimum,pending.authenticationOrder);characterSessions.prune(minimum);}
    private void beginInventoryWorldJoin(Session s){
        if(sessions.get(s.address)!=s)return;
        UUID id=s.grant.characterId();if(!inventories.admissionAllowed(id))throw new IllegalArgumentException("character_deleted_or_deleting");
        inventories.activate(id);s.inventoryPinned=true;s.inventoryPreparation=inventories.ensureDefaults(id);s.locationLease=locations.prepare(id);
    }
    private void beginPreparedWorldJoin(Session s,LocalAccounts.Grant grant,UUID protocol){
        if(sessions.get(s.address)!=s)return;
        if(!inventories.admissionAllowed(grant.characterId()))throw new IllegalArgumentException("character_deleted_or_deleting");
        s.grant=grant;s.restoredState=locations.state(grant.characterId());if(s.restoredState!=null){s.yaw=s.restoredState.yaw();s.pitch=s.restoredState.pitch();if(!s.rust){s.handContainer=HandPackets.equipped(s.restoredState.hand())?s.restoredState.hand():HandPackets.PRIMARY;s.holstered=s.restoredState.holstered();}s.damageWall=s.restoredState.damagedAt();if(s.damageWall>0)s.lastDamage=System.nanoTime()-Math.min(3_600_000L,Math.max(0,System.currentTimeMillis()-s.damageWall))*1_000_000L;}s.gameplayMode=playerRules.initial(grant.characterId());s.faction=inventories.faction(grant.characterId());s.entity=entityIds.actor();s.pos=spawn(s);beginPlacement(s,placementCandidates(s,true));s.firearm=UUID.randomUUID();byte[] starter=starterMagazine.clone();ByteBuffer state=ByteBuffer.wrap(starter);int offset=starter.length-18;state.putLong(offset,s.firearm.getMostSignificantBits()).putLong(offset+8,s.firearm.getLeastSignificantBits());
            s.effects=CharacterEffects.read(inventories.gameplay(grant.characterId()),medicines,System.currentTimeMillis());inventories.prepare(grant.characterId(),new ItemStack(20004,1,0,starter),new ItemStack(12714,90,0,new byte[0]),()->refreshWeapon(s,()->{if(sessions.get(s.address)==s){s.inventoryReady=true;completeJoin(s);}}),error->{enqueue(s,0,GamePackets.chat(error));remove(s);});
    }
    private byte[] profileRecord(Session viewer,Session target,String name)throws Exception{
        var gameplay=inventories.gameplay(character(target));
        String status=gameplay.has("profileDescription")?gameplay.get("profileDescription").getAsString():"";
        long playedMillis=(System.nanoTime()-target.joinedNanos)/1_000_000L;
        return nativePackets.playerProfile(name,
            Factions.nativeName(target.faction),status,playedMillis,(int)target.deathGeneration,gameplay.has("profileCard")?Base64.getDecoder().decode(gameplay.get("profileCard").getAsString()):new byte[0],inventories.profileTags(character(target)),gameplay,viewer==target);
    }
    /** The showcase page of the profile asks for the player's own record (request 61, response 76). */
    private boolean profileRpc(Session s,byte[] body)throws IOException{
        var request=MailPackets.request(body);if(request.type()!=61||!s.ready)return false;
        try{enqueue(s,0,Wire.dynamic("977073877",MailPackets.reply(request.seq(),76,profileRecord(s,s,s.grant.name()))));}catch(Exception failure){throw new IOException("own_profile",failure);}
        return true;
    }
    private void sceneConfiguration(Session s,byte[] body)throws IOException{
        if(profileRpc(s,body))return;
        if(postRpc(s,body)||serviceRpc(s,body))return;if(barterRpc(s,body)||s.ready&&newYearTree!=null&&newYearTree.request(s,body))return; // barter tree and storage, New Year tree
        byte[] catalog=ProfileCatalog.reply(body,cardDesigns);
        if(catalog!=null){enqueueOrRetire(s,catalog);return;}
        LootboxPackets.Open opening=LootboxPackets.request(body);if(opening!=null){openLootboxes(s,opening);return;}
        LootboxPackets.Reroll again=LootboxPackets.reroll(body);if(again!=null){rerollCase(s,again);return;}
        var request = SceneConfigurationPackets.request(body);
        if(request==null){byte[] empty=RustRpc.kitEmptyReply(false,body);if(empty!=null)enqueue(s,0,Wire.dynamic(MailPackets.CF_REPLY,empty));return;}
        if (s.sceneReads.containsKey(request.sequence()) ||
                s.waitingSceneReads.containsKey(request.sequence())) return;
        // A single native placement batch may immediately inspect every object it created.
        if (s.waitingSceneReads.size() >= SceneEditPackets.MAX_BATCH) {
            sceneDenied++;
            enqueue(s, 0, GamePackets.chat("scene_configuration_busy"));
            return;
        }
        s.waitingSceneReads.put(request.sequence(), request);
        dispatchSceneReads(s);
    }

    private void dispatchSceneReads(Session s) {
        var waiting = s.waitingSceneReads.values().iterator();
        while (s.sceneReads.size() < 8 && waiting.hasNext()) {
            var request = waiting.next();
            var future = sceneAccess.queuedConfiguration(s.sceneWriter, request, sceneScope(s));
            s.sceneReads.put(request.sequence(), new SceneRead(request.identity(), future));
            waiting.remove();
        }
    }

    private static List<Long> sceneScope(Session s){
        // UUID lookup still uses the global catalog. Bound its nearby fallback
        // independently from the client's streaming distance.
        return s.chunks.around((int)Math.floor(s.pos[0]/16),(int)Math.floor(s.pos[2]/16),ChunkWindow.RADIUS);
    }
    private boolean canDropNow(Session s){return s.hp>0&&!s.respawning&&s.teleport==null;}
    private void ackDrop(Session s,int sequence){enqueue(s,0,InventoryPackets.ack(0,sequence));}
    private void rejectDrop(Session s,int sequence,String reason){
        lastItemFailure=reason;
        inventorySnapshot(s,0);
        ackDrop(s,sequence);
    }
    private static final double ITEM_PICKUP_REACH=4;
    private void pickupItem(Session player,int entity){
        long monotonic=System.nanoTime();
        if(player.hp<=0||player.respawning||player.teleport!=null
                ||monotonic-player.lastItemPickup<100_000_000L)return;
        player.lastItemPickup=monotonic;
        var body=worldItems.byEntity(entity);
        if(body==null||body.throwingSession!=null||body.claiming||body.expiring
                ||!player.worldItemsSeen.containsKey(body.item.id())||!groundItemChunkVisible(player,body.position))return;
        if(body.item.pickupOwner()!=null&&!body.item.pickupOwner().equals(player.grant.name()))return;
        if(System.currentTimeMillis()>=body.item.expires()||inventories.busy(character(player)))return;
        var at=body.position;
        double[] eye=CharacterScale.eye(player.pos,player.posture.locomotion(),player.characterScale);
        double x=at.x()-eye[0],y=at.y()-eye[1],z=at.z()-eye[2];
        if(x*x+y*y+z*z>ITEM_PICKUP_REACH*ITEM_PICKUP_REACH)return;

        body.claiming=true;
        inventories.collectWorldItem(character(player),body.item.id(),itemWorld,plan->{
            itemCollected++;
            if(sessions.get(player.address)==player)inventoryChanged(player,plan,()->{});
        },error->{
            body.claiming=false;
            itemFailures++;
            lastItemFailure=error;
        });
    }

    private void dropItem(Session s,WorldItemPackets.Drop request){
        itemRequests++;
        int sequence=request.sequence();
        Integer key=sequence==65535?null:sequence;
        if(itemDrops.pending(s,key))return;
        if(key!=null){
            if(s.dropSequence!=-1&&((sequence-s.dropSequence)&65535)>=32768||sequence==s.dropSequence){
                ackDrop(s,sequence);
                return;
            }
            s.dropSequence=sequence;
        }
        if(!canDropNow(s)){rejectDrop(s,sequence,"drop_not_ready");return;}
        Inventory.Address source=request.address()==null?new Inventory.Address(0,s.handContainer,0):request.address();
        ItemStack expected=StorageLayout.validAddress(source)&&source.aggregate()<2?inventory(s).at(source):null;
        if(expected==null){rejectDrop(s,sequence,"world_item_source");return;}
        long now=System.nanoTime();
        var requestState=new QueuedDrop(sequence,s.life,source,expected);
        if(itemDrops.offer(s,requestState,key,Math.toIntExact(64+expected.residentBytes()),now)==InventoryTransferQueue.Admission.FULL){
            rejectDrop(s,sequence,"world_item_queue_full");
            return;
        }
        advanceItemDrops(s,now);
    }
    private void advanceItemDrops(Session s,long now){
        if(!itemDrops.hasWaiting(s))return;
        if(!canDropNow(s)){
            var waiting=itemDrops.cancelWaiting(s);
            if(!waiting.isEmpty()){
                inventorySnapshot(s,0);
                for(var entry:waiting)ackDrop(s,entry.value().sequence());
            }
            return;
        }
        if(now-s.lastItemDrop<50_000_000L||inventories.busy(character(s)))return;
        var batch=itemDrops.start(s,1);
        if(batch.isEmpty())return;
        var entry=batch.get(0);
        QueuedDrop request=entry.value();
        ItemStack current=inventory(s).at(request.source());
        if(request.life()!=s.life||now-entry.at()>15_000_000_000L||current==null
                ||current.count()!=request.expected().count()||!current.mergeable(request.expected())){
            itemDrops.complete(s,batch);
            rejectDrop(s,request.sequence(),"world_item_request_stale");
            return;
        }
        s.lastItemDrop=now;
        double[] position=CharacterScale.eye(s.pos,s.posture.locomotion(),s.characterScale);
        double eye=position[1]-s.pos[1];
        position[1]-=.3f;
        var velocity=szserver.world.WorldItems.throwVelocity(s.yaw,s.pitch,eye,random);
        inventories.dropWorldItem(character(s),request.source(),itemWorld,position,
                new double[]{velocity.x(),velocity.y(),velocity.z()},plan->{
                    itemDropped++;
                    if(itemDrops.complete(s,batch)&&sessions.get(s.address)==s)
                        inventoryChanged(s,plan,()->ackDrop(s,request.sequence()));
                },error->{
                    lastItemFailure=error;
                    itemFailures++;
                    if(itemDrops.complete(s,batch)&&sessions.get(s.address)==s){
                        rejectDrop(s,request.sequence(),error);
                        enqueue(s,0,GamePackets.chat("Не удалось выбросить предмет: "+error));
                    }
                });
    }
    private static boolean groundItemChunkVisible(Session player,World.Vec position){
        if(player.teleport!=null||player.respawning||player.teleportGuard.awaitingArrival())return false;
        long key=chunkKey((int)Math.floor(position.x()/16),(int)Math.floor(position.z()/16));
        return player.window.inside(key)&&player.chunks.contains(key);
    }
    private static int worldItemLane(szserver.world.WorldItems.Body body){return body.throwingSession==null?1:0;}
    private record DetectorPoint(float x,float z){}
    private void detectorPoints(Session s,List<DetectorPoint> points){
        if(points.equals(s.detectorPoints))return;
        enqueueOrRetire(s,Wire.dynamic("1097562556",Wire.bytes(out->{
            out.writeInt(points.size());for(var p:points){out.writeFloat(p.x());out.writeFloat(p.z());}
        })));
        s.detectorPoints=points;
    }
    private void operateDetector(Session s,boolean enabled,double seconds){
        if(s.detectorPending||s.holstered&&s.handOverride==null||s.hp<=0||s.respawning)return;
        var slot=s.handOverride!=null?s.handOverride.address():new Inventory.Address(0,s.handContainer,0);
        var held=inventory(s).at(slot);
        if(held==null||inventories.busy(character(s)))return;
        s.detectorPending=true;
        inventories.detector(character(s),slot,held,enabled,seconds,(plan,result)->{
            s.detectorPending=false;
            if(sessions.get(s.address)!=s)return;
            s.checkedDetector=result.stack();s.scanningItem=result.active()?result.stack():null;
            s.detectorRange=result.range();s.detectorChargeAt=System.nanoTime();s.nextDetectorView=0;
            inventoryChanged(s,plan,()->{});
            if(!result.active())detectorPoints(s,List.of());
        },failure->{s.detectorPending=false;if(seconds==0)enqueueOrRetire(s,GamePackets.chat(failure));});
    }
    // weather and emission for the Rust client
    private void sendRust(Session s,List<RustWeather.Packet> frames){for(var f:frames)s.lanes[0].queued.append(s.dialect.pinned(f.rustId(),f.body()));}
    /** Client schedules without thunder and light rain: base copies east of the map and the Bar. */
    private static boolean seasonalWeather(double[] p){return !(p[0]>3000&&p[2]<-1500)&&!(p[0]>-1750&&p[0]<-1250&&p[2]>-5400&&p[2]<-4900);}
    /** Ends the weather last sent to this session and starts the current one. Skipped during an emission. */
    private void rustWeather(Session s,long now){
        if(!s.rust||!s.ready||s.respawning||s.teleport!=null)return;var state=environment.state();String want=state.weather().wireName();
        if(want.equals("ejection")&&(ejection.active()||now-RustDialect.lastEmissionEnd<120_000L))want="auto";
        long ends=state.weatherUntil()>now?state.weatherUntil():now+3_600_000L;double hour=(Math.floorMod(state.worldTime(),24000L)/1000d+6)%24;boolean first=s.rustWeather==null;
        if(first)s.rustWeather="auto";
        if(!want.equals(s.rustWeather)){
            if(!s.rustWeather.equals("auto"))sendRust(s,RustWeather.stop(s.rustWeather,winter||s.rustWinter,now).packets());
            if(s.rustWinter&&!winter){s.rustWinter=false;enqueue(s,0,GamePackets.context(s.loginProtocol,locationName.current(),hasNearVoice(s),false));}
            s.rustWeather=want;s.rustPeer.weatherDay=-1;s.rustWeatherAgain=0;
            if(!want.equals("auto"))rustWeatherStart(s,want,hour,now,ends,first);
        }else if(!want.equals("auto")&&s.rustWeatherAgain>0&&now>=s.rustWeatherAgain)rustWeatherStart(s,want,hour,now,ends,true);
        else if(s.rustPeer.weatherDay>0)s.rustPeer.weatherDay=RustWeather.start(want,winter||s.rustWinter,seasonalWeather(s.pos),hour,now,ends,true).day();
    }
    private void rustWeatherStart(Session s,String want,double hour,long now,long ends,boolean joining){
        var plan=RustWeather.start(want,winter||s.rustWinter,seasonalWeather(s.pos),hour,now,ends,joining);
        if(plan.needsWinter()&&!winter&&!s.rustWinter){s.rustWinter=true;enqueue(s,0,GamePackets.context(s.loginProtocol,locationName.current(),hasNearVoice(s),true));}
        s.rustPeer.weatherDay=plan.day();s.rustWeatherAgain=plan.refresh()>0?now+plan.refresh():0;sendRust(s,plan.packets());rustWeatherShown=want+" -> "+plan.shown();
    }
    private String rustWeatherShown="";
    /** Clock packets; also sets the day for RustDialect (changes at 24:00, 6000 ticks before the server day). */
    private byte[] clockFrames(szserver.persistence.EnvironmentClock anchor,long nowMillis){RustDialect.solarDay=Math.floorDiv(anchor.at(nowMillis).ticks()+6000,24000L);return EnvironmentPackets.clock(anchor,nowMillis);}
    private void publishEjection(){
        if(!ejection.active())RustDialect.lastEmissionEnd=System.currentTimeMillis();
        ejectionFrame=ejectionFrame();
        for(Session s:List.copyOf(sessions.values()))if(s.ready)enqueueOrRetire(s,ejectionFrame);
    }
    /** Text key of the place where a character was last, null = unknown. */
    private String placeKey(UUID id){
        try{
            var at=locations.position(id);if(at==null)at=point(spawn);
            String base=worldEvents==null?null:worldEvents.base(at.x(),at.z());return base!=null?base:worldLoot==null?null:worldLoot.titleKey(at.x(),at.z());
        }catch(RuntimeException unavailable){return null;}
    }
    private byte[] ejectionFrame(){
        try{return nativePackets.ejection(ejection.active()?ejection.phase().name():null,ejection.start,ejection.active()?ejection.phaseStart:RustDialect.lastEmissionEnd,ejection.id);}
        catch(Exception e){throw new IllegalStateException("ejection_packet",e);}
    }
    /** Emission and snowstorm for a new player. The Java client can lose them while it makes the world, so it gets them with its first movement and twice more. */
    private void sky(Session s){
        s.skyShown++;s.skyNext=System.nanoTime()+5_000_000_000L;enqueueOrRetire(s,ejection.active()?ejectionFrame:ejectionFrame());
        if(stormFrame!=null)enqueueOrRetire(s,stormFrame);
    }
    /** Time of the next planned emission, 0 = none. */
    private long nextEmission(){return emissions!=null&&emissions.scheduled()?emissions.nextStart:0;}
    private byte[] stormFrame(){
        try{return nativePackets.snowstorm(storm.active()?storm.phase().name():null,storm.start,storm.active()?storm.phaseStart:storm.lastEnd,storm.id);}
        catch(Exception e){throw new IllegalStateException("snowstorm_packet",e);}
    }
    private void publishStorm(){stormFrame=stormFrame();for(Session s:List.copyOf(sessions.values()))if(s.ready)enqueueOrRetire(s,stormFrame);}
    private void stormAlert(boolean start,long now){
        int count=start?storm.startAlerts:storm.endAlerts;if(count<=0)return;
        byte[] alert=NativeSocialPackets.snowstormAlert(start,java.util.concurrent.ThreadLocalRandom.current().nextInt(count),now);
        for(Session s:List.copyOf(sessions.values()))if(s.ready)enqueueOrRetire(s,alert);
    }
    private void advanceStorm(long now){
        if(storm==null)return;
        if(storm.active()){
            if(storm.advance(now,nextEmission())){publishStorm();if(storm.phase()==Snowstorm.Phase.ENDING)stormAlert(false,now);}
            return;
        }
        if(ejection.active()||sessions.values().stream().noneMatch(x->x.ready))return;
        if(storm.notice(now))stormAlert(true,now);
        if(storm.due(now,nextEmission())){storm.begin(now);publishStorm();}
    }
    private void setWinter(boolean on){
        if(winter==on)return;
        winter=on;for(Session peer:List.copyOf(sessions.values()))if(peer.ready)enqueueOrRetire(peer,GamePackets.context(peer.loginProtocol,locationName.current(),hasNearVoice(peer),winter));
    }
    /** Cold of the storm for a player in the open; the base is warm. */
    private void advanceCold(Session s){
        if(storm==null||skyLight==null||s.pos==null)return;long now=System.currentTimeMillis();
        if(storm.active()||s.sickness.states().containsKey("FROST")){if(now>=s.warmAt){s.warmAt=now+250;s.warm=warm(s);}}else s.warm=false;
        if(s.inBase||s.warm||s.gameplayMode!=PlayerRules.Mode.STALKER)return;
        var cold=storm.coldAt(worldLoot==null?null:worldLoot.locationKey(s.pos[0],s.pos[2]));if(cold==null||cold.perSecond()<=0)return;
        if(skyLight.at(s.pos[0],s.pos[1]+1.5*s.characterScale,s.pos[2])<cold.light())return;
        SicknessRules.Profile profile=null;for(var p:sicknessRules.profiles())if(p.id().equals(cold.sickness()))profile=p;if(profile==null)return;
        var felt=s.sickness.states().get(profile.kind());float dose=Snowstorm.dose(cold,felt==null?0:felt.power());if(dose<=0)return;
        var out=new TreeMap<>(s.hazard);out.merge(cold.sickness(),new Hazards.Dose(dose,1),(a,b)->a.strength()>=b.strength()?a:b);s.hazard=Collections.unmodifiableMap(out);
    }
    private void advanceEjection(long now){
        if(!ejection.active()){
            if(emissions!=null&&emissions.due(now)&&sessions.values().stream().anyMatch(x->x.ready))startEmission(now);
            return;
        }
        if(ejection.advance(now)){
            publishEjection();
            if(!ejection.active()){if(emissions!=null)emissions.scheduleAfter(ejection,now);if(storm!=null)storm.emissionEnded(now,nextEmission());if(loot!=null)loot.emissionEnded(readySessions());return;}
            emissionAlertAt=now+alertDelay();
        }
        emissionAlerts(now);
        if(ejection.damage(now)<=0)return;
        for(Session s:List.copyOf(sessions.values()))if(s.ready&&!s.respawning&&s.hp>0&&!ejection.sheltered(s.pos))
            damage(null,DeathSource.EJECTION,s,ejection.damage(now,s.pos),s.pos,null,new double[3],false);
    }
    private Map<String,Object> withLight(Map<String,Object> m){m.put("skyLight",skyLight==null?Map.of():skyLight.status());return m;}
    private Map<String,Object> withWeather(Map<String,Object> m){m.put("weatherError",emissionWeatherError);return m;}
    private long alertDelay(){int lo=ejection.alertDelayMin,hi=ejection.alertDelayMax;return 1000L*(hi<=lo?lo:java.util.concurrent.ThreadLocalRandom.current().nextInt(lo,hi+1));}
    /** Starts an emission: state, sky, alert timer. */
    private void startEmission(long now){
        if(storm!=null&&storm.active()){storm.end(now,0);publishStorm();}
        ejection.start(now);if(emissions!=null)emissions.started();publishEjection();emissionAlertAt=now+alertDelay();
        if(emissions!=null&&emissions.weather){
            try{environment.update(new EnvironmentCommands.Request(null,null,EnvironmentCommands.Weather.EJECTION,(int)(ejection.totalMillis()/1000)+30));emissionWeatherError="";}
            catch(RuntimeException e){emissionWeatherError=String.valueOf(e.getMessage());}
        }
    }
    /** One radio alert per stage, 5-10 s after it begins. Text and sound are in the client. */
    private void emissionAlerts(long now){
        if(emissionAlertAt==0||now<emissionAlertAt||emissions!=null&&!emissions.alerts)return;
        emissionAlertAt=0;
        int state=ejection.index,count=ejection.phase().alerts();if(count<=0)return;
        byte[] alert=NativeSocialPackets.ejectionAlert(state,java.util.concurrent.ThreadLocalRandom.current().nextInt(count),now);
        for(Session s:List.copyOf(sessions.values()))if(s.ready)enqueueOrRetire(s,alert);
    }
    private void scanArtefacts(Session s,long now){
        if(now<s.nextDetectorView||s.detectorPending)return;
        s.nextDetectorView=now+500_000_000L;
        ItemStack held=s.respawning||s.hp<=0?null:s.handOverride!=null?s.handOverride.item():s.holstered?null:inventory(s).at(new Inventory.Address(0,s.handContainer,0));
        if(s.scanningItem!=held){s.scanningItem=null;detectorPoints(s,List.of());}
        try{
            if(s.detectorRead!=null){
                if(!s.detectorRead.isDone())return;
                var state=s.detectorRead.get();s.detectorRead=null;
                if(state!=null&&held==state.stack()&&state.active()){
                    s.scanningItem=held;s.detectorRange=state.range();s.detectorChargeAt=now;
                }
            }
            if(held!=s.checkedDetector){
                if(held!=null)s.detectorRead=inventories.readDetector(held);
                s.checkedDetector=held;
            }
        }catch(Exception error){s.detectorRead=null;s.nextDetectorView=now+2_000_000_000L;}
        if(s.scanningItem==null)return;
        var center=point(s.pos);
        var points=worldItems.all().stream().filter(b->!b.claiming&&!b.expiring
                &&Set.of("artefakt","ravent/multiset_artefact").contains(inventories.catalog().get(b.item.stack().id()).type()))
            .filter(b->Math.hypot(b.position.x()-center.x(),b.position.z()-center.z())<=s.detectorRange)
            .sorted(Comparator.comparingDouble(b->Math.hypot(b.position.x()-center.x(),b.position.z()-center.z())))
            .limit(16).map(b->new DetectorPoint((float)b.position.x(),(float)b.position.z())).toList();
        detectorPoints(s,points);
        double elapsed=(now-s.detectorChargeAt)/1e9;
        if(elapsed>=5)operateDetector(s,true,elapsed);
    }
    private void advanceWorldItems(){
        long now=System.currentTimeMillis();
        worldItems.sync(inventories.worldItems(),now);
        for(var gone:worldItems.removed()){
            for(Session s:List.copyOf(sessions.values()))if(s.worldItemsSeen.remove(gone.item.id())!=null){
                if(gone.broken()&&s.boltImpactEffects){
                    boolean predicted=gone.prediction>=0&&s.incarnation.equals(gone.throwingSession);
                    enqueueOrRetire(s,GrenadePackets.boltImpact(gone.entity,gone.position,predicted));
                }else if(gone.broken()&&s.rust&&gone.projectile!=null){byte[] hit=GrenadePackets.boltHit(gone.entity,gone.position,gone.projectile);if(hit.length>0)enqueueOrRetire(s,hit);}
                enqueueOrRetire(s,worldItemLane(gone),WorldItemPackets.remove(gone.entity));
            }
            entityIds.release(gone.entity);
        }
        if(tick%20==0){int left=2;for(var saved:inventories.worldItems().values())if(!saved.world().equals(itemWorld)&&now>=saved.expires()&&remoteItemExpiry.add(saved.id())){
            inventories.expireWorldItem(saved.id(),now).whenComplete((v,error)->{try{adminTask(()->{remoteItemExpiry.remove(saved.id());if(error!=null)itemFailures++;});}catch(RejectedExecutionException stopped){}});if(--left==0)break;
        }}
        List<Session> players=sessions.values().stream().filter(s->s.ready&&!s.respawning&&s.hp>0&&s.teleport==null).toList();
        worldItems.step(players.stream().map(s->point(s.pos)).toList(),chunkSettings.distance()*16);
        var boltEvents=resolveBoltImpacts();
        int settlements=2,expirations=2;
        var bodies=new ArrayList<>(worldItems.all());
        for(int index=0;index<bodies.size();index++){var body=bodies.get((int)Math.floorMod((long)tick*17+index,bodies.size()));
            if(body.throwingSession!=null||body.claiming||body.expiring)continue;
            if(now>=body.item.expires()){
                if(expirations-->0&&now>=body.retry){body.expiring=true;inventories.expireWorldItem(body.item.id(),now).whenComplete((v,error)->{if(error!=null)try{adminTask(()->{body.expiring=false;body.retry=System.currentTimeMillis()+1000;itemFailures++;});}catch(RejectedExecutionException stopped){}});}continue;
            }
            if(body.ground&&body.velocity.x()==0&&body.velocity.y()==0&&body.velocity.z()==0&&!body.settledSaved&&!body.settlePending&&settlements-->0&&now>=body.retry){
                body.settlePending=true;var p=body.position;inventories.settleWorldItem(body.item.id(),p.x(),p.y(),p.z()).whenComplete((v,error)->{try{adminTask(()->{body.settlePending=false;if(error==null)body.settledSaved=true;else{body.retry=System.currentTimeMillis()+1000;itemFailures++;}});}catch(RejectedExecutionException stopped){}});
            }
        }
        for(Session s:List.copyOf(sessions.values()))if(s.ready){
            Set<UUID> visible=new HashSet<>();
            for(var body:bodies){
                if(body.expiring)continue;
                var p=body.position;
                boolean tracked=body.throwingSession==null?groundItemChunkVisible(s,p):
                    Math.abs(p.x()-s.pos[0])<64&&Math.abs(p.z()-s.pos[2])<64&&Math.abs(p.y()-s.pos[1])<48;
                if(tracked)visible.add(body.item.id());
            }
            for(var it=s.worldItemsSeen.keySet().iterator();it.hasNext();){UUID id=it.next();if(!visible.contains(id)){for(var body:bodies)if(body.item.id().equals(id)){enqueueOrRetire(s,worldItemLane(body),WorldItemPackets.remove(body.entity));break;}it.remove();}}
            int sent=0;for(int n=0;n<bodies.size()&&sent<32;n++){var body=bodies.get((int)Math.floorMod((long)tick*32+n,bodies.size()));if(!visible.contains(body.item.id()))continue;
                // Queue item traffic behind terrain and complete tile records on their reliable lane.
                int lane=worldItemLane(body);
                if(lane==1&&(s.completeTiles!=null||s.lanes[lane].queued.size()>=32))continue;
                ItemMotion motion=new ItemMotion(body.position,body.velocity);
                ItemMotion previous=s.worldItemsSeen.get(body.item.id());
                if(previous==null){
                    if(body.throwingSession==null)enqueueOrRetire(s,lane,WorldItemPackets.spawn(body.entity,body.position,body.item.stack()));
                    else {
                        enqueueOrRetire(s,GrenadePackets.bolt(body.entity,body.position,body.projectile));
                        if(s.incarnation.equals(body.throwingSession)&&body.prediction>=0)
                            enqueueOrRetire(s,GrenadePackets.prediction(body.entity,body.prediction));
                    }
                    enqueueOrRetire(s,lane,WorldItemPackets.update(body));s.worldItemsSeen.put(body.item.id(),motion);sent++;
                }
                else if(body.velocity.x()!=0||body.velocity.y()!=0||body.velocity.z()!=0||!motion.equals(previous)){
                    enqueueOrRetire(s,lane,WorldItemPackets.update(body));s.worldItemsSeen.put(body.item.id(),motion);sent++;
                }
            }
        }
        for(var event:boltEvents)publishBoltImpact(event);
    }

    private void lootboxPreview(Session s,int item){
        try{if(s.hp<=0||s.respawning)throw new IllegalArgumentException("lootbox_not_available");inventories.lootboxes().available(item);safeZone(s,item);int count=LootboxOpening.count(inventory(s),item);if(count<1)throw new IllegalArgumentException("lootbox_missing");s.lootboxItem=item;boolean tradeable=inventories.lootboxes().tradeable(item);enqueue(s,0,LootboxPackets.preview(item,tradeable?0:count,tradeable?count:0,tradeable));}
        catch(IllegalArgumentException error){enqueue(s,0,GamePackets.chat(lootboxError(error.getMessage())));}
    }
    private void safeZone(Session s,int box){if(!s.inBase&&inventories.lootboxes().safeZoneOnly(box))throw new IllegalArgumentException("lootbox_safe_zone");}
    private static String lootboxError(String error){
        if(error==null)return "Не удалось открыть ящик.";
        return switch(error){case "lootbox_safe_zone"->"Открыть можно только в безопасной зоне.";case "inventory_full"->"Освободите место в рюкзаке: ящик и ключ сохранены.";case "lootbox_key_missing"->"Для открытия не хватает подходящих ключей.";case "lootbox_missing"->"В рюкзаке не хватает этих ящиков.";case "inventory_busy"->"Дождитесь завершения предыдущего действия.";case "not_enough_money"->"Недостаточно рублей.";case "lootbox_reward_gone"->"Этого предмета уже нет в рюкзаке.";case "lootbox_reroll_limit"->"Больше замен нет.";default->"Не удалось открыть ящик: "+error;};
    }
    private void openLootboxes(Session s,LootboxPackets.Open request){
        LootReply existing=s.lootReplies.get(request.sequence());if(existing!=null){if(existing.request.equals(request)){if(existing.frame!=null)enqueue(s,0,existing.frame);}else enqueue(s,0,GamePackets.chat("lootbox_request_sequence_conflict"));return;}
        if(request.sequence()<=s.lootSequence){enqueue(s,0,LootboxPackets.denied(request.sequence()));return;}
        s.lootSequence=request.sequence();LootReply reply=new LootReply(request);s.lootReplies.put(request.sequence(),reply);while(s.lootReplies.size()>8)s.lootReplies.remove(s.lootReplies.keySet().iterator().next());
        java.util.function.Consumer<String> failed=error->{reply.frame=LootboxPackets.denied(request.sequence());if(sessions.get(s.address)==s){inventorySnapshot(s,0);enqueue(s,0,reply.frame);enqueue(s,0,GamePackets.chat(lootboxError(error)));}};
        if(s.hp<=0||s.respawning||s.lootboxItem!=request.item()){failed.accept("lootbox_not_available");return;}
        try{safeZone(s,request.item());}catch(IllegalArgumentException outside){failed.accept(outside.getMessage());return;}
        inventories.openLootboxes(character(s),request.item(),request.count(),result->{
            int rerolls=inventories.lootboxes().rerollPrices(request.item()).length;s.openedCase=rerolls==0?null:new OpenedCase(result.receipt(),request.item(),result.boxes());
            reply.frame=LootboxPackets.result(request.sequence(),result.receipt(),result.boxes().stream().map(box->box.stream().map(LootboxOpening.Given::shown).toList()).toList(),rerolls);if(sessions.get(s.address)==s){inventoryChanged(s,result.plan(),()->{});enqueue(s,0,reply.frame);}},failed);
    }
    private int caseRerolls;
    /** "Заменить": the prizes of the chosen boxes are destroyed and drawn again for roubles, reroll_price of the case for each box. */
    private void rerollCase(Session s,LootboxPackets.Reroll request){
        var open=s.openedCase;java.util.function.Consumer<String> failed=error->{if(sessions.get(s.address)==s){inventorySnapshot(s,0);enqueue(s,0,LootboxPackets.rerolled(request.sequence(),false,List.of()));enqueue(s,0,GamePackets.chat(lootboxError(error)));}};
        if(open==null||open.busy||!open.receipt.equals(request.receipt())||s.hp<=0||s.respawning||request.boxes().last()>=open.boxes.size()){failed.accept("lootbox_not_available");return;}
        long[] prices=inventories.lootboxes().rerollPrices(open.item);if(open.used>=prices.length){failed.accept("lootbox_reroll_limit");return;}
        try{safeZone(s,open.item);}catch(IllegalArgumentException outside){failed.accept(outside.getMessage());return;}
        UUID owner=character(s);long price=prices[open.used]*request.boxes().size();if(!economy.spend(owner,price)){failed.accept("not_enough_money");return;}
        open.busy=true;var chosen=List.copyOf(request.boxes());
        inventories.rerollLootboxes(owner,open.item,chosen.stream().map(open.boxes::get).toList(),result->{
            open.busy=false;open.used++;caseRerolls++;var rows=new ArrayList<LootboxPackets.Replaced>();
            for(int i=0;i<chosen.size();i++){var box=result.boxes().get(i);open.boxes.set(chosen.get(i),box);for(int n=0;n<box.size();n++)rows.add(new LootboxPackets.Replaced(chosen.get(i),n,box.get(n).shown()));}
            if(sessions.get(s.address)==s){inventoryChanged(s,result.plan(),()->{});enqueue(s,0,LootboxPackets.rerolled(request.sequence(),true,rows));}
        },error->{open.busy=false;economy.earn(owner,price);failed.accept(error);});
    }
    /** Editing blocks and objects needs admin rights and "/blocks on" in this session. */
    private boolean mayEdit(Session s){return playerRules.entitled(character(s))&&s.blockEditing;}
    private boolean sceneWriteAllowed(Session s){
        if(!playerRules.entitled(character(s))||!playerRules.editor(character(s),worldEditors)){sceneDenied++;enqueue(s,0,GamePackets.chat("scene_configuration_requires_world_editor"));return false;}advanceSceneConfiguration(s);if(s.sceneSaves.size()>=128){sceneDenied++;enqueue(s,0,GamePackets.chat("scene_write_queue_full"));return false;}return true;
    }
    private void anomaliesTick(){
        anomalyClock++;var targets=new ArrayList<AnomalySimulation.Target>();var players=new HashMap<String,Session>();var copies=new HashMap<String,PlayerClones.Clone<Session>>();var npcs=new HashMap<String,World.View>();var stasis=new HashMap<Session,UUID>();
        for(var s:sessions.values()){s.anomalySlow=1;if(s.anomalyMirrorUntil!=0&&(s.hp<=0||anomalyClock>=s.anomalyMirrorUntil)){s.anomalyMirrorUntil=0;refreshStats(s);}if(s.ready)players.put("player:"+character(s)+":"+s.life,s);if(s.ready&&s.hp>0&&!s.respawning&&s.teleport==null&&s.gameplayMode==PlayerRules.Mode.STALKER){String key="player:"+character(s)+":"+s.life;players.put(key,s);targets.add(new AnomalySimulation.Target(key,s.entity,point(s.pos),.3*s.characterScale,CharacterScale.height(s.posture.locomotion(),s.characterScale),s.hp,s.stats,false));}}
        for(var c:clones.all())if(c.health>0&&targets.size()<256){String key="clone:"+c.entity;copies.put(key,c);targets.add(new AnomalySimulation.Target(key,c.entity,point(c.state.position),.3*c.state.scale,CharacterScale.height(c.state.locomotion,c.state.scale),c.health,c.state.stats,false));}
        for(var n:world.snapshot().entities())if(n.health()>0&&targets.size()<256&&players.values().stream().anyMatch(p->Math.hypot(p.pos[0]-n.x(),p.pos[2]-n.z())<96)){String key="npc:"+n.id()+":"+n.incarnation();npcs.put(key,n);var b=n.body();targets.add(new AnomalySimulation.Target(key,botEntities.getOrDefault(botKey(n),-1),new World.Vec(n.x(),n.y(),n.z()),Math.max(b.xx()-b.x(),b.zz()-b.z())*.5,b.yy()-b.y(),n.health(),n.stats(),true));}
        if(anomalyQuery!=null&&anomalyQuery.isDone()){try{anomalyScene=anomalyQuery.join();anomalyScene.authorization().checkCurrent();anomalySceneAt=anomalyClock;}catch(RuntimeException error){anomalyScene=null;anomalyErrors++;}anomalyQuery=null;}
        if(anomalyScene!=null)try{anomalyScene.authorization().checkCurrent();if(anomalyClock-anomalySceneAt>20)anomalyScene=null;}catch(RuntimeException stale){anomalyScene=null;}
        var bolts=new ArrayList<World.Vec>();for(var body:worldItems.all())if(isBolt(body.item))bolts.add(body.position);
        if(anomalyQuery==null&&(anomalyScene==null||anomalyClock%4==0)&&(!targets.isEmpty()||!bolts.isEmpty())){
            var areas=new LinkedHashMap<String,szserver.world.SceneCollision.Box>();for(var t:targets){var p=t.position();int x=(int)Math.floor(p.x()/8),y=(int)Math.floor(p.y()/8),z=(int)Math.floor(p.z()/8);areas.putIfAbsent(x+":"+y+":"+z,new szserver.world.SceneCollision.Box(x*8-4,y*8-4,z*8-4,x*8+12,y*8+12,z*8+12));}for(var p:bolts){int x=(int)Math.floor(p.x()/8),y=(int)Math.floor(p.y()/8),z=(int)Math.floor(p.z()/8);areas.putIfAbsent(x+":"+y+":"+z,new szserver.world.SceneCollision.Box(x*8-4,y*8-4,z*8-4,x*8+12,y*8+12,z*8+12));}anomalyQuery=fpvMap.anomalies(new ArrayList<>(areas.values()));
        }
        var circuses=new HashSet<UUID>();if(anomalyScene!=null)for(var z:anomalyScene.zones())if(z.kind().equals("circus")){
            circuses.add(z.id());for(var viewer:sessions.values())if(viewer.ready&&Math.hypot(viewer.pos[0]-z.center().x(),viewer.pos[2]-z.center().z())<128&&viewer.anomalyCircuses.add(z.id()))for(int i=0;i<3;i++){
                int orbit=i+1;float phase=(float)((anomalyClock*2+i*120)%360),radius=(float)(z.radius()*.75);
                enqueue(viewer,0,Wire.dynamic("535532075",Wire.bytes(out->{out.writeLong(z.id().getMostSignificantBits());out.writeLong(z.id().getLeastSignificantBits());out.writeInt(orbit);})));
                enqueue(viewer,0,Wire.dynamic("1278965999",Wire.bytes(out->{out.writeLong(z.id().getMostSignificantBits());out.writeLong(z.id().getLeastSignificantBits());out.writeInt(orbit);out.writeFloat(phase);out.writeFloat(radius);out.writeFloat(2);})));}
        }
        for(var viewer:sessions.values())viewer.anomalyCircuses.retainAll(circuses);
        var events=anomalies.step(anomalyClock,anomalyScene==null?List.of():anomalyScene.zones(),targets);
        for(var e:events){Session victim=players.get(e.target().key());var clone=copies.get(e.target().key());var npc=npcs.get(e.target().key());var z=e.zone();
            if(victim!=null&&(victim.hp<=0||victim.respawning||victim.teleport!=null)&&!e.type().equals("leave"))continue;
            switch(e.type()){
                case "damage"->{double[] source={z.center().x(),z.center().y(),z.center().z()};if(victim!=null){if(damage(null,DeathSource.anomaly(z),victim,e.amount(),source,victim.pos,new double[3],false))react(victim,z.channel());}else if(clone!=null)damageClone(null,z.asset(),clone,e.amount(),clone.state.position,new double[3],false);else if(npc!=null)damageBot(null,npc,(float)(e.amount()*(living==null?1:living.anomalyDamage(npc.id()))),false);}
                case "mirror"->{if(victim!=null){boolean active=victim.anomalyMirrorUntil>anomalyClock;victim.anomalyMirrorUntil=anomalyClock+Math.round(e.amount());if(!active)refreshStats(victim);}}
                case "slow"->{if(npc!=null&&anomalyClock%2==0)world.submit(w->w.anomalySlow(npc.id(),npc.incarnation(),e.amount()));if(victim!=null){victim.anomalySlow=Math.min(victim.anomalySlow,e.amount());stasis.merge(victim,z.id(),(a,b)->a.compareTo(b)<=0?a:b);}}
                case "velocity"->{if(npc!=null){double[] v=e.velocity();world.submit(w->w.impulse(npc.id(),npc.incarnation(),new World.Vec(v[0],v[1],v[2]),e.set()));}if(victim!=null)enqueue(victim,0,Wire.frame(1033,Wire.bytes(out->{double[] v=e.velocity();for(int i=0;i<3;i++)out.writeDouble(v[i]+(e.set()?0:victim.velocity[i]));out.writeBoolean(true);})));}
                case "activate"->{for(var viewer:sessions.values())if(viewer.ready&&Math.hypot(viewer.pos[0]-z.center().x(),viewer.pos[2]-z.center().z())<128){int entity=viewer==victim?0:e.target().entity();enqueue(viewer,0,Wire.dynamic("1726532531",Wire.bytes(out->{out.writeLong(z.id().getMostSignificantBits());out.writeLong(z.id().getLeastSignificantBits());out.writeInt(entity);})));}}
                case "enter","leave"->{for(var viewer:sessions.values())if(viewer.ready&&e.target().entity()>=0&&Math.hypot(viewer.pos[0]-z.center().x(),viewer.pos[2]-z.center().z())<128){int entity=viewer==victim?0:e.target().entity();enqueue(viewer,0,Wire.dynamic("1410763904",Wire.bytes(out->{out.writeLong(z.id().getMostSignificantBits());out.writeLong(z.id().getLeastSignificantBits());out.writeInt(entity);out.writeBoolean(e.type().equals("leave"));})));}}
            }
        }
        for(var s:sessions.values())if(s.ready){UUID next=s.hp>0&&!s.respawning&&s.teleport==null?stasis.get(s):null;if(!Objects.equals(next,s.anomalyStasis)){if(s.anomalyStasis!=null)stasisOverlay(s,s.anomalyStasis,false);if(next!=null)stasisOverlay(s,next,true);s.anomalyStasis=next;}}
    }
    private boolean isBolt(WorldItem item){return boltRules.containsKey(item.stack().id());}
    private record BoltEvent(szserver.world.AnomalyZone zone,int entity,World.Vec impact){}
    /** Resolve contacts before publishing the tick's projectile positions. */
    private List<BoltEvent> resolveBoltImpacts(){
        List<szserver.world.AnomalyZone> zones=List.of();
        if(anomalyScene!=null)try{
            anomalyScene.authorization().checkCurrent();
            zones=anomalyScene.zones();
        }catch(RuntimeException stale){anomalyScene=null;}
        List<BoltEvent> events=new ArrayList<>();
        Set<UUID> live=new HashSet<>();
        for(var body:worldItems.all()){
            UUID id=body.item.id();
            if(!isBolt(body.item))continue;
            live.add(id);
            boolean triggered=boltTriggered.contains(id);
            World.Vec from=body.previousPosition();
            var impact=triggered?null:BoltAnomalies.funnelImpact(zones,from,body.position);
            if(impact==null){
                long contactTick=anomalyClock+1; // Actor contacts later in this same server tick.
                var trampoline=BoltAnomalies.trampolineImpact(zones,from,body.position,body.velocity,
                    zone->anomalies.boltReady(contactTick,zone));
                if(trampoline!=null&&anomalies.activateCooldownBolt(contactTick,trampoline.zone())){
                    body.rebound(trampoline.point(),trampoline.rebound());
                    boltTriggered.add(id);
                    boltTriggers++;
                    if(!trampoline.zone().disabledEffect())events.add(new BoltEvent(trampoline.zone(),body.entity,null));
                    continue;
                }
            }
            if(triggered)continue;
            var zone=impact==null?BoltAnomalies.containing(zones,from,body.position):impact.zone();
            if(zone==null||impact==null&&zone.kind().equals("funnel"))continue;
            if(zone.kind().equals("electra")&&!anomalies.activateCooldownBolt(anomalyClock+1,zone))continue;
            if(impact!=null){
                body.position=impact.point();
                body.velocity=impact.rebound();
                body.ground=false;
            }
            boltTriggered.add(id);
            boltTriggers++;
            if(!zone.disabledEffect())events.add(new BoltEvent(zone,body.entity,impact==null?null:impact.point()));
        }
        boltTriggered.retainAll(live);
        return events;
    }
    private void publishBoltImpact(BoltEvent event){
        var zone=event.zone();
        UUID id=zone.id();
        World.Vec at=event.impact();
        byte[] legacy=Wire.dynamic("1726532531",Wire.bytes(out->{
            out.writeLong(id.getMostSignificantBits());out.writeLong(id.getLeastSignificantBits());out.writeInt(event.entity());
        }));
        byte[] packet=at==null?legacy:Wire.dynamic("szmods.bridge.FunnelImpact",Wire.bytes(out->{
            out.writeLong(id.getMostSignificantBits());out.writeLong(id.getLeastSignificantBits());
            out.writeFloat((float)at.x());out.writeFloat((float)at.y());out.writeFloat((float)at.z());
        }));
        for(Session viewer:sessions.values())if(viewer.ready&&Math.hypot(viewer.pos[0]-zone.center().x(),viewer.pos[2]-zone.center().z())<128)
            enqueueOrRetire(viewer,viewer.pointFunnelImpacts?packet:legacy);
    }
    private void releaseAnomalies(Session s){
        for(var event:anomalies.removeTarget("player:"+character(s)+":"+s.life))if(event.type().equals("leave"))for(Session viewer:sessions.values())if(viewer.ready){int entity=viewer==s?0:s.entity;UUID id=event.zone().id();enqueue(viewer,0,Wire.dynamic("1410763904",Wire.bytes(out->{out.writeLong(id.getMostSignificantBits());out.writeLong(id.getLeastSignificantBits());out.writeInt(entity);out.writeBoolean(true);})) );}
        if(s.anomalyStasis!=null){stasisOverlay(s,s.anomalyStasis,false);s.anomalyStasis=null;}s.anomalySlow=1;if(s.anomalyMirrorUntil!=0){s.anomalyMirrorUntil=0;refreshStats(s);}
    }
    private void stasisOverlay(Session s,UUID id,boolean active){enqueue(s,0,Wire.dynamic("1149446340",Wire.bytes(out->{out.writeLong(id.getMostSignificantBits());out.writeLong(id.getLeastSignificantBits());out.writeByte(active?0:1);})) );}
    // The native controller echoes applied impulses/capture phases. Neither echo grants damage or movement authority.
    private void anomalyVelocityEcho(byte[] body)throws IOException{if(body.length!=25)throw new IOException("anomaly_velocity_echo_size");var in=ByteBuffer.wrap(body);for(int i=0;i<3;i++)if(!Double.isFinite(in.getDouble()))throw new IOException("anomaly_velocity_echo_value");if((in.get()&255)>1)throw new IOException("anomaly_velocity_echo_flag");anomalyVelocityEchoes++;}
    private void anomalyForceEcho(byte[] body)throws IOException{AnomalySettings.captureEcho(body);}
    private void anomalyStrengthSave(Session s,byte[] body)throws IOException{if(!sceneWriteAllowed(s))return;sceneWrite(s,sceneAccess.queuedAnomalyStrength(s.sceneWriter,szserver.client.AnomalySettings.strength(body),sceneScope(s)));}
    private void anomalyConfigurationSave(Session s,byte[] body)throws IOException{
        if(!sceneWriteAllowed(s))return;var portal=szserver.client.PortalPackets.settings(body);sceneWrite(s,portal==null?sceneAccess.queuedAnomaly(s.sceneWriter,szserver.client.AnomalySettings.save(body),sceneScope(s)):sceneAccess.queuedPortal(s.sceneWriter,portal,sceneScope(s)));
    }
    private void sceneConfigurationSave(Session s,byte[] body,boolean compressed)throws IOException{
        if(!sceneWriteAllowed(s))return;SceneConfigurationPackets.Save request=compressed?SceneConfigurationPackets.settings(body):SceneConfigurationPackets.save(body);sceneWrite(s,sceneAccess.queuedSave(s.sceneWriter,request,sceneScope(s)));
    }
    private void sceneEdit(Session s,String kind,byte[] body){if(!sceneWriteAllowed(s))return;sceneWrite(s,sceneAccess.queuedEdit(s.sceneWriter,kind,body,sceneScope(s)));}
    private void sceneWrite(Session s,CompletableFuture<JsonObject> future){
        if(future.isCompletedExceptionally()){try{future.join();}catch(CompletionException error){if(error.getCause() instanceof RejectedExecutionException){sceneDenied++;enqueue(s,0,GamePackets.chat("scene_write_queue_full"));return;}}}s.sceneSaves.addLast(new SceneSave(System.nanoTime(),future));
    }
    private void advanceSceneConfiguration(Session s){
        for(var iterator=s.sceneReads.values().iterator();iterator.hasNext();){
            var read=iterator.next();
            if(!read.future().isDone())continue;
            try{
                byte[] reply=read.future().join();
                if(s.lanes[0].queued.size()+(reply.length+FRAGMENT-1)/FRAGMENT>=MAX_QUEUE)continue;
                enqueue(s,0,reply);
            }catch(CompletionException error){
                sceneFailed++;
                sceneError(s,"read",read.object(),error.getCause());
                enqueue(s,0,GamePackets.chat("Не удалось открыть настройки объекта."));
            }
            iterator.remove();
        }
        if (!s.waitingSceneReads.isEmpty()) dispatchSceneReads(s);
        while(!s.sceneSaves.isEmpty()&&s.sceneSaves.peekFirst().future().isDone()){
            var completed=s.sceneSaves.removeFirst();
            sceneMaxWriteMs=Math.max(sceneMaxWriteMs,(System.nanoTime()-completed.started())/1e6);
            try{
                JsonObject result=completed.future().join();
                if(result.has("sceneUnplaced")){
                    var rows=result.getAsJsonArray("sceneUnplaced");
                    sceneUnplaced+=rows.size();
                    var first=rows.get(0).getAsJsonObject();
                    sceneError(s,"place",null,new IllegalArgumentException(first.toString()));
                    enqueue(s,0,GamePackets.chat("Не удалось создать объекты ("+rows.size()+"). Первый: "+first.get("asset").getAsString()));
                }else if(result.get("status").getAsString().equals("committed"))enqueue(s,0,GamePackets.chat("Изменения объекта сохранены."));
            }catch(CompletionException error){
                sceneFailed++;
                sceneError(s,"write",null,error.getCause());
                enqueue(s,0,GamePackets.chat("Не удалось сохранить изменения объекта."));
            }
        }
    }
    private void sceneError(Session s,String operation,UUID object,Throwable error){
        long now=System.nanoTime();
        if(now<s.nextSceneErrorLog)return;
        s.nextSceneErrorLog=now+1_000_000_000L;
        String detail=String.valueOf(error).replace('\r',' ').replace('\n',' ');
        System.err.printf("[scene-editor] %s object=%s chunks=%d error=%s%n",operation,object,s.chunks.size(),detail.substring(0,Math.min(768,detail.length())));
    }
    private void join(Session s,UUID protocol){
        if(sessions.get(s.address)!=s)return;
        enqueue(s,0,Wire.concat(GamePackets.context(protocol,locationName.current(),hasNearVoice(s),winter),GamePackets.locationNames(locationName.current()),s.rust?GamePackets.openWorld():new byte[0],GamePackets.snapshot(),szserver.client.ChunkDistancePackets.frame(s.window.radius()),scaledReady(s),GamePackets.vitals(tick,0,s.hp,s.maxHp,s.animation.aiming())));
        enqueue(s,0,GamePackets.attributes(tick,0,equipment(s)));inventorySnapshot(s,0);syncLoadoutHand(s);
        var initialEnvironment=environment.state();enqueue(s,0,clockFrames(environment.clockAnchor(),System.currentTimeMillis()));
        enqueue(s,0,inventories.quickSlotsFrame(character(s)));sendEffects(s,List.of(),s.effects.active(System.currentTimeMillis()));sendPulseEffects(s,List.of(),s.pulses.effects(System.currentTimeMillis()));sendSickness(s,true);
        var profileState=inventories.gameplay(character(s));
        if(profileState.has("profileCard"))try{
            s.cardAttribute=nativePackets.cardAttribute(Base64.getDecoder().decode(profileState.get("profileCard").getAsString()));
        }catch(Exception invalid){System.err.println("invalid_saved_player_card: "+invalid);}
        traderMarkers(s);
        sendPermissions(s,true);enqueue(s,0,GamePackets.attributes(++tick,0,playerRelations(s)));enqueue(s,0,moneyAttribute(economy.balance(character(s))));pushCurrency(s,character(s),"sleeves");enqueue(s,0,allianceState.frame());if(signals!=null)signals.joined(s);post.seen(character(s),s.grant.name());s.ready=true;friendsJoined(s);if(newYearTree!=null)newYearTree.joined(s);s.joinedNanos=System.nanoTime();syncQuests(s,true);
        if(!inventories.factionChosen(character(s))){s.choosingFaction=true;enqueue(s,0,FactionChoice.open());}
        var savedSettings=inventories.gameplay(character(s));
        s.overloadDisabled=savedSettings.has("overloadDisabled")&&savedSettings.get("overloadDisabled").getAsBoolean();
        if(s.rust)sky(s);
        byte[] joined=NativeSocialPackets.notification("Игрок на сервере",s.grant.name()+" вошёл в мир",System.currentTimeMillis());
        for(Session viewer:List.copyOf(sessions.values()))if(viewer!=s&&viewer.ready)enqueueOrRetire(viewer,joined);
        sendPulseEffects(s,List.of(),s.pulses.effects(System.currentTimeMillis()));resetPoses(s);for(Session viewer:sessions.values())if(viewer!=s&&viewer.ready&&viewer.scaleCapable)sendScale(viewer,s);for(Session other:sessions.values())if(other!=s&&other.ready){enqueue(other,0,Wire.concat(GamePackets.spawn(s.entity,s.grant.name(),s.pos,s.yaw,s.pitch),GamePackets.attributes(tick,s.entity,equipment(s)),GamePackets.attributes(tick,s.entity,remoteHand(s)),GamePackets.attributes(tick,s.entity,playerRelations(s)),GamePackets.vitals(tick,s.entity,s.hp,s.maxHp,s.animation.aiming())));enqueue(s,0,Wire.concat(GamePackets.spawn(other.entity,other.grant.name(),other.pos,other.yaw,other.pitch),GamePackets.attributes(tick,other.entity,equipment(other)),GamePackets.attributes(tick,other.entity,remoteHand(other)),GamePackets.attributes(tick,other.entity,playerRelations(other)),GamePackets.vitals(tick,other.entity,other.hp,other.maxHp,other.animation.aiming()),knockShown(other)));}
            chunkWindow(s);System.out.println("Native joined: "+s.grant.name()+" entity="+s.entity);
    }
    private UUID character(Session s){return s.grant.characterId();}
    /** What the hand hits with: the knife, or null for fists. An empty weapon slot shows fists too. */
    private ItemStack meleeWeapon(Session s,int kind){return s.knock.down()||kind!=2&&s.handContainer!=5?null:inventory(s).at(new Inventory.Address(0,5,0));}
    private boolean meleeHand(Session s,int kind){return kind==2||s.knock.down()||s.handContainer==5||HandPackets.equipped(s.handContainer)&&inventory(s).at(new Inventory.Address(0,s.handContainer,0))==null;}
    private void meleeSwing(Session s,byte[] body)throws IOException{
        if(body.length!=8)throw new IOException("melee_swing_size");ByteBuffer raw=ByteBuffer.wrap(body);int kind=raw.getInt(),combo=raw.getInt();if(kind<0||kind>2||combo<0||combo>32)throw new IOException("melee_swing_kind");
        long now=System.nanoTime();ItemStack knife=meleeWeapon(s,kind);int id=knife==null?GameInventory.FISTS:knife.id();if(s.hp<=0||s.holstered||s.handOverride!=null||s.physicalPending||s.unjamming!=null||s.unjammingPending||!s.weaponActions.isEmpty()||!meleeHand(s,kind)||s.reloadAt!=0||now+15_000_000L<s.nextAttack||now<s.drawUntil||inventories.busy(character(s)))return;
        MeleeProfile profile=inventories.melee(id,kind,combo);if(profile==null)return;long interval=(long)(Math.max(profile.delay(),profile.cooldown())*1e9);s.animation.swing(kind);
        if(kind==2)visualHand(s,HandPackets.MELEE,now+interval);
        weaponVisualAction(s,id,kind==1?PlayerAnimationPackets.Action.STRIKE:PlayerAnimationPackets.Action.SWING);
        endProtection(s);s.nextAttack=now+interval;s.sceneSwingResolved=false;s.swing=new Swing(kind,combo,knife,now+(long)(profile.delay()*1e9),now+interval+750_000_000,profile);
    }
    private void meleeHit(Session s,byte[] body)throws IOException{
        if(body.length<7||body.length>8192)throw new IOException("melee_hit_size");var in=Wire.input(body);int kind=in.readByte(),combo=in.readByte();in.readInt();int count=in.readUnsignedByte();if(count<1||count>16)throw new IOException("melee_targets_limit");Set<Integer> claims=new HashSet<>();
        for(int n=0;n<count;n++){if(in.readUnsignedByte()!=0)return;claims.add(in.readInt());for(int coordinate=0;coordinate<6;coordinate++)if(!Double.isFinite(in.readDouble()))throw new IOException("melee_geometry_nonfinite");if(!Float.isFinite(in.readFloat()))throw new IOException("melee_geometry_nonfinite");int absent=in.readUnsignedByte();if(absent>1)throw new IOException("melee_bone_presence");if(absent==0&&in.readUTF().length()>128)throw new IOException("melee_bone_limit");}if(in.available()!=0)throw new IOException("melee_trailing_bytes");
        meleeResolve(s,kind,combo,claims);
    }
    /** claims == null: every replicated target in reach is a candidate. */
    private void meleeResolve(Session s,int kind,int combo,Set<Integer> claims){
        Swing swing=s.swing;long now=System.nanoTime();ItemStack knife=meleeWeapon(s,kind);lastMelee=Map.of("stage","claim","kind",kind,"combo",combo,"targets",claims==null?Set.of():claims,"pending",swing!=null,"hand",s.handContainer,"untilReadyMs",swing==null?0:(swing.ready()-now)/1e6);if(swing==null||knife!=swing.weapon()||s.hp<=0||s.holstered||!meleeHand(s,kind)||kind!=swing.kind()||combo!=swing.combo()||now<swing.ready()-150_000_000||now>swing.expires())return;s.swing=null;
        double yaw=Math.toRadians(s.yaw),pitch=Math.toRadians(s.pitch);double[] eye=CharacterScale.eye(s.pos,s.posture.locomotion(),s.characterScale),forward={-Math.sin(yaw)*Math.cos(pitch),-Math.sin(pitch),Math.cos(yaw)*Math.cos(pitch)};
        List<MeleeCandidate> candidates=new ArrayList<>();long life=s.life;
        for(Session target:sessions.values())if(target!=s&&target.ready&&target.hp>0&&target.gameplayMode==PlayerRules.Mode.STALKER&&(claims==null||claims.contains(target.entity))){
            double[] point=CharacterScale.closestPoint(eye,target.pos,target.posture.locomotion(),target.characterScale);double d=PlayerPosture.meleeDistance(eye,point,forward,swing.profile());if(d<0)continue;long targetLife=target.life;float amount=swing.profile().damage(s.stats,target.stats);
            candidates.add(new MeleeCandidate(target.entity,d,point,amount,()->{if(s.gameplayMode==PlayerRules.Mode.STALKER&&sessions.get(target.address)==target&&target.life==targetLife&&target.hp>0)damage(s,DeathSource.MELEE,target,amount,s.pos,null,new double[3],false);}));
        }
        for(var clone:clones.all())if(clone.health>0&&clone.recipients.contains(s)&&(claims==null||claims.contains(clone.entity))){
            double[] point=CharacterScale.closestPoint(eye,clone.state.position,clone.state.locomotion,clone.state.scale);double d=PlayerPosture.meleeDistance(eye,point,forward,swing.profile());if(d<0)continue;float amount=swing.profile().damage(s.stats,clone.state.stats);
            candidates.add(new MeleeCandidate(clone.entity,d,point,amount,()->damageClone(s,clone,amount,point,new double[3],false)));
        }
        for(World.View bot:world.snapshot().entities()){
            Integer entity=botEntities.get(botKey(bot));if(bot.health()<=0||entity==null||!s.bots.contains(botKey(bot))||claims!=null&&!claims.contains(entity))continue;
            var mob=MobVisuals.species(bot.id());double[] point=PlayerPosture.meleePoint(eye,mob==null?bot.collisionParts():List.of(mobBox(mob,bot,0)),forward,swing.profile());if(point==null)continue;double d=PlayerPosture.meleeDistance(eye,point,forward,swing.profile());float amount=(float)(swing.profile().damage(s.stats,bot.stats())*(swing.weapon()==null?1:MutantDamage.melee(inventories.catalog().get(swing.weapon().id()).properties(),"mutant".equals(killKind(bot.id())))));
            candidates.add(new MeleeCandidate(entity,d,point,amount,()->damageBot(s,bot,amount,false)));
        }
        candidates.sort(Comparator.comparingDouble(MeleeCandidate::distance));
        if(candidates.isEmpty()){
            lastMelee=Map.of("stage","miss","kind",kind,"combo",combo,"pending",false);
            if(!s.sceneSwingResolved)damageSceneMelee(s,swing);
        }else visibleMelee(s,life,swing,eye,List.copyOf(candidates),now+1_000_000_000L,0,!s.sceneSwingResolved);
    }
    private void placeBarricade(Session s,Inventory.Address address){
        if(!s.ready||s.hp<=0||s.teleport!=null||s.barricadePending||address.aggregate()>1
            ||address.aggregate()==1&&address.container()!=0)return;
        UUID character=character(s);
        ItemStack item=inventory(s).at(address);
        if(item==null||inventories.busy(character))return;
        var type=inventories.catalog().get(item.id());
        var config=type.properties();
        String asset=BarricadePlacementPackets.placementAsset(type.type(),config);
        if(asset==null)return;
        if(BarricadePlacementPackets.burner(config)&&(storm==null||!storm.active())){barricadeReply(s,"Горелку можно использовать только во время бури");return;}
        double yaw=Math.toRadians(s.yaw),pitch=Math.toRadians(s.pitch);
        var eye=point(CharacterScale.eye(s.pos,s.posture.locomotion(),s.characterScale));
        var aim=new World.Vec(-Math.sin(yaw)*Math.cos(pitch),-Math.sin(pitch),Math.cos(yaw)*Math.cos(pitch));
        long life=s.life;
        double degrees=s.yaw%360;
        UUID object=UUID.randomUUID();
        s.barricadePending=true;
        fpvMap.barricadePlacement(eye,aim,eye.y()-s.pos[1],degrees,asset).whenComplete((placement,error)->{
            barricadeCompleted.add(()->{
                if(sessions.get(s.address)!=s||s.life!=life||s.hp<=0||s.teleport!=null){s.barricadePending=false;return;}
                if(error!=null){
                    Throwable cause=error instanceof CompletionException && error.getCause()!=null?error.getCause():error;
                    if(cause instanceof IllegalArgumentException)barricadeReply(s,"Установка: "+cause.getMessage());
                    else{System.err.println("[scene-placement] "+cause);barricadeReply(s,"Не удалось проверить место установки");}
                    return;
                }
                try{placement.checkCurrent();}
                catch(IllegalArgumentException stale){barricadeReply(s,"Установка: попробуйте ещё раз");return;}
                inventories.mutate(character,before->{
                    if(!Objects.equals(before.at(address),item))throw new IllegalArgumentException("Предмет перемещён");
                    return before.remove(address,1);
                },removed->{
                    if(sessions.get(s.address)==s)inventorySnapshot(s,0);
                    sceneAccess.place(object,asset,placement.position(),degrees).whenComplete((result,failed)->{
                        barricadeCompleted.add(()->{
                            if(failed==null){
                                var blast=inventories.mineBlast(item.id());
                                if(blast!=null)placedMines.put(object,new PlacedMine(object,areaActor(s),s.grant.name(),placement.position(),degrees,blast,config,System.nanoTime()));
                                if(BarricadePlacementPackets.burner(config))placedFires.put(object,new PlacedFire(placement.position(),config.get("burn_range").getAsDouble(),System.nanoTime()+TimeUnit.SECONDS.toNanos(config.get("burn_time_sec").getAsLong())));
                                barricadeReply(s,null);return;
                            }
                            inventories.mutate(character,before->before.give(item.count(1)),refund->{
                                if(sessions.get(s.address)==s)inventorySnapshot(s,0);
                                barricadeReply(s,"Установка: установка отклонена, предмет возвращён");
                            },problem->{System.err.println("[barricade-refund] "+problem);barricadeReply(s,"Установка: не удалось вернуть предмет");});
                        });
                    });
                },problem->barricadeReply(s,problem));
            });
        });
    }
    private static final class PlacedMine {
        final UUID id;
        final AreaRelations.Actor owner;
        final String name;
        final World.Vec position;
        final ExplosiveProfile blast;
        final double yaw,range,horizontal,vertical;
        final long armed,expires,delay;
        long detonation,retryAfter;
        boolean removing;
        PlacedMine(UUID id,AreaRelations.Actor owner,String name,World.Vec position,double yaw,ExplosiveProfile blast,JsonObject cfg,long now){
            this.id=id;this.owner=owner;this.name=name;this.position=position;this.yaw=Math.toRadians(yaw);this.blast=blast;
            range=cfg.get("range").getAsDouble();horizontal=cfg.get("horizontal_angle").getAsDouble();vertical=cfg.get("vertical_angle").getAsDouble();
            armed=now+TimeUnit.MILLISECONDS.toNanos(cfg.get("activation_time").getAsLong());
            expires=now+java.time.Duration.parse(cfg.get("lifetime").getAsString()).toNanos();
            delay=cfg.has("explosion_delay_duration")?java.time.Duration.parse(cfg.get("explosion_delay_duration").getAsString()).toNanos():0;
        }
        boolean contains(double[] feet,double height){
            double x=feet[0]-position.x(),z=feet[2]-position.z(),distance=Math.hypot(x,z);
            double y=Math.max(feet[1]-position.y(),Math.max(0,position.y()-feet[1]-height));
            if(Math.hypot(distance,y)>range||y>.06+distance*Math.tan(Math.toRadians(Math.min(vertical,89.9))))return false;
            return horizontal>=360||distance<.001||(-Math.sin(yaw)*x+Math.cos(yaw)*z)/distance>=Math.cos(Math.toRadians(horizontal));
        }
    }
    private final Map<UUID,PlacedMine> placedMines=new HashMap<>();
    private void advanceMines(long now){
        for(var mine:placedMines.values()){
            if(mine.removing||now<mine.armed||now<mine.retryAfter)continue;
            if(mine.detonation==0&&now<mine.expires){
                for(var player:sessions.values())if(player.ready&&player.hp>0&&!player.respawning&&player.gameplayMode==PlayerRules.Mode.STALKER
                        &&mine.contains(player.pos,CharacterScale.height(player.posture.locomotion(),player.characterScale))){
                    mine.detonation=now+mine.delay;break;
                }
            }
            boolean blast=mine.detonation!=0&&now>=mine.detonation;
            if(!blast&&now<mine.expires)continue;
            mine.removing=true;
            sceneAccess.damage((int)Math.floor(mine.position.x()/16),(int)Math.floor(mine.position.z()/16),mine.id,SceneDamage.Kind.TRIGGER,1)
                .whenComplete((ok,error)->barricadeCompleted.add(()->{
                    if(error!=null){
                        Throwable cause=error;while(cause.getCause()!=null)cause=cause.getCause();
                        if(!"mine_already_removed".equals(cause.getMessage())){
                            mine.removing=false;mine.retryAfter=System.nanoTime()+1_000_000_000L;return;
                        }
                    }
                    placedMines.remove(mine.id);
                    if(error==null&&blast)explodeMine(mine);
                }));
        }
    }
    private void explodeMine(PlacedMine mine){explode(mine.id,mine.position,mine.blast,mine.name,mine.owner);}
    private void explode(UUID id,World.Vec position,ExplosiveProfile blast,String name,AreaRelations.Actor owner){
        double[] origin={position.x(),position.y()+.05,position.z()};
        byte[] fx=Wire.dynamic("1155277618",blast.presentation(origin[0],origin[1],origin[2]));
        damageSceneBlast(position,blast);
        for(Session target:List.copyOf(sessions.values())){
            if(!target.ready||target.pos==null)continue;
            if(distance(target.pos,origin)<256)enqueueOrRetire(target,fx);
            float amount=grenadeDamage(blast,position,target.pos,target.stats);
            if(amount<=0||target.hp<=0)continue;
            long life=target.life;
            double[] end={target.pos[0],target.pos[1]+.9,target.pos[2]};
            java.util.function.BooleanSupplier valid=()->sessions.get(target.address)==target&&target.life==life&&target.hp>0;
            visibleDamage(origin,end,valid,()->combatBarriers.submit(id,origin,end,amount,valid,
                ()->damage(null,DeathSource.MINE.lethal(GrenadePackets.centre(blast,position,target.pos)),name,owner,target,amount,origin,null,new double[3],false),shield->{}),0);
        }
    }
    private void barricadeReply(Session s,String message){
        s.barricadePending=false;
        if(message!=null&&sessions.get(s.address)==s)enqueueOrRetire(s,GamePackets.chat(message));
    }
    private void damageSceneMelee(Session s,Swing swing){
        double yaw=Math.toRadians(s.yaw),pitch=Math.toRadians(s.pitch),reach=swing.profile().reach();
        double[] eye=CharacterScale.eye(s.pos,s.posture.locomotion(),s.characterScale);
        double[] end={eye[0]-Math.sin(yaw)*Math.cos(pitch)*reach,eye[1]-Math.sin(pitch)*reach,eye[2]+Math.cos(yaw)*Math.cos(pitch)*reach};
        double amount=swing.profile().damage(s.stats,Map.of());
        damageSceneRay(s,eye,end,SceneDamage.Kind.MELEE,d->amount);
    }
    private void damageSceneRay(Session shooter,double[] from,double[] to,SceneDamage.Kind kind,java.util.function.DoubleUnaryOperator damage){
        long life=shooter.life;
        fpvMap.sceneHit(point(from),point(to)).whenComplete((hit,error)->{
            if(error!=null||hit==null)return;
            if(!combatCompleted.offer(()->{
                try{hit.authorization().checkCurrent();}catch(IllegalArgumentException stale){return;}
                var target=hit.contact();
                applySceneDamage(shooter,life,target.x(),target.z(),target.id(),kind,damage.applyAsDouble(target.distance()));
            }))combatCompletionDrops.incrementAndGet();
        });
    }
    private void damageSceneBlast(World.Vec center,ExplosiveProfile profile){
        if(profile.strength()<=0||profile.radius()<=0)return;
        fpvMap.sceneBlast(center,profile.radius()).whenComplete((hits,error)->{
            if(error!=null||hits.isEmpty())return;
            if(!combatCompleted.offer(()->{
                try{hits.get(0).authorization().checkCurrent();}catch(IllegalArgumentException stale){return;}
                for(var hit:hits){
                    var target=hit.contact();
                    double falloff=Math.min(1,target.distance()/profile.radius());
                    double damage=profile.strength()+falloff*(profile.minimumStrength()-profile.strength());
                    applySceneDamage(null,0,target.x(),target.z(),target.id(),SceneDamage.Kind.EXPLOSION,damage);
                }
            }))combatCompletionDrops.incrementAndGet();
        });
    }
    private void applySceneDamage(Session shooter,long life,int x,int z,UUID id,SceneDamage.Kind kind,double amount){
        if(!Double.isFinite(amount)||amount<=0)return;
        world.submit(w->w.damageableScene(x,z,id)).thenCompose(eligible->eligible
            ?sceneAccess.damage(x,z,id,kind,Math.min(amount,1_000_000)):CompletableFuture.completedFuture(null)).whenComplete((result,error)->{
            if(error!=null&&!(error instanceof RejectedExecutionException))
                System.err.println("[scene-combat] "+error.getMessage());
            if(shooter!=null&&error==null&&result!=null&&result.has("status")&&"committed".equals(result.get("status").getAsString())){
                if(!combatCompleted.offer(()->{
                    if(sessions.get(shooter.address)==shooter&&shooter.life==life&&shooter.ready)
                        enqueueOrRetire(shooter,GamePackets.objectHit());
                }))combatCompletionDrops.incrementAndGet();
            }
        });
    }
    private record MeleeCandidate(int entity,double distance,double[] point,float damage,Runnable hit){}
    private void visibleMelee(Session attacker,long life,Swing swing,double[] eye,List<MeleeCandidate> candidates,long deadline,int retries,boolean checkScene){
        var rays=candidates.stream().map(c->new szserver.world.MapObstructionAccess.Ray(new World.Vec(eye[0],eye[1],eye[2]),new World.Vec(c.point()[0],c.point()[1],c.point()[2]))).toList();
        fpvMap.nearestVisible(rays).whenComplete((result,error)->{
            if(!combatCompleted.offer(()->{
                if(sessions.get(attacker.address)!=attacker||attacker.life!=life||attacker.hp<=0||attacker.holstered||!meleeHand(attacker,swing.kind())||System.nanoTime()>deadline)return;
                if(meleeWeapon(attacker,swing.kind())!=swing.weapon())return;
                Throwable failure=error;while(failure instanceof CompletionException&&failure.getCause()!=null)failure=failure.getCause();
                if(failure==null)try{result.authorization().checkCurrent();}catch(IllegalArgumentException stale){failure=stale;}
                if(failure!=null){if("block_publication_stale".equals(failure.getMessage())&&retries<2){visibleMelee(attacker,life,swing,eye,candidates,deadline,retries+1,checkScene);return;}visibilityErrors++;return;}
                if(result.index()<0){
                    blockedHits++;
                    lastMelee=Map.of("stage","blocked","kind",swing.kind(),"combo",swing.combo());
                    if(checkScene){
                        double amount=swing.profile().damage(attacker.stats,Map.of());
                        damageSceneRay(attacker,eye,candidates.get(0).point(),SceneDamage.Kind.MELEE,d->amount);
                    }
                    return;
                }
                var candidate=candidates.get(result.index());lastMelee=Map.of("stage","hit","kind",swing.kind(),"combo",swing.combo(),"target",candidate.entity(),"distance",candidate.distance());combatBarriers.submit(UUID.nameUUIDFromBytes((character(attacker)+":"+life+":"+swing.ready()).getBytes(java.nio.charset.StandardCharsets.UTF_8)),eye,candidate.point(),Math.max(.001f,swing.profile().damage(attacker.stats,Map.of())),
                    ()->sessions.get(attacker.address)==attacker&&attacker.life==life&&attacker.hp>0&&System.nanoTime()<=deadline,candidate.hit(),contact->lastMelee=Map.of("stage","shield","target",candidate.entity()));
            }))combatCompletionDrops.incrementAndGet();
        });
    }
    /** Weapon property "lethal shot". */
    private boolean lethalShot(GameInventory.Weapon weapon){var p=inventories.catalog().get(weapon.factory()).properties();return p.has("disable_knock_out")&&p.get("disable_knock_out").getAsBoolean();}
    /** Counts the protection after leaving or entering a base down on the screen. */
    private void advanceGreenZones(long now){
        for(Session s:readySessions()){if(s.greenUntil==0)continue;int left=GreenZone.left(s.greenUntil,now);if(left==0||s.hp<=0){endProtection(s);continue;}if(left!=s.greenShown){s.greenShown=left;enqueue(s,0,GreenZone.counter(left));}}
    }
    /** Nobody shoots in a base, whoever stands there. The magazine stays as it is. */
    private boolean ceasefire(Session s){return s.inBase&&s.gameplayMode==PlayerRules.Mode.STALKER;}
    private long baseShotsRefused;
    /** True when the player may not fire here; tells why, at most every 3 seconds. */
    private boolean quietZone(Session s){
        if(!ceasefire(s))return false;baseShotsRefused++;long now=System.currentTimeMillis();
        if(now>=s.quietTold){s.quietTold=now+3000;enqueue(s,0,ZoneBannerPackets.centre("base_ceasefire",ZoneBannerPackets.ALERT,CrucialWire.Text.key("stalker.hud.safezone.label"),2,60));syncAmmo(s);}
        return true;
    }
    private void endProtection(Session s){if(s.greenUntil==0)return;s.greenUntil=0;s.greenShown=0;enqueue(s,0,GreenZone.over());}
    private void suicide(Session s){if(s.hp<=0||s.respawning||s.teleport!=null)return;damage(null,DeathSource.SUICIDE,s,s.hp,s.pos,null,new double[3],false);}
    private boolean damage(Session attacker,DeathSource cause,Session victim,float amount,double[] source,double[] impact,double[] impulse,boolean head){return damage(attacker,cause,victim,amount,source,impact,impulse,head,null);}
    private boolean damage(Session attacker,DeathSource cause,Session victim,float amount,double[] source,double[] impact,double[] impulse,boolean head,PlateShot bullet){
        return damage(attacker,cause,attacker==null?null:attacker.grant.name(),attacker==null?null:areaActor(attacker),victim,amount,source,impact,impulse,head,bullet);
    }
    private void react(Session s,String channel){
        if(s.hp<=0||!s.reactions.hit(channel,s.stats,System.currentTimeMillis()))return;
        refreshStats(s);vitals(s);
    }
    /** Points of stopping power = damage of the hit x (round + weapon) / 100; they slow the player for a moment. */
    private void stopped(Session s,float damage,com.google.gson.JsonObject weapon,com.google.gson.JsonObject round){
        if(s.hp<=0||!sicknessRules.stops())return;float points=(float)(damage*MutantDamage.stopping(weapon,round)/100);if(!(points>0))return;
        var before=s.sickness.states().getOrDefault("STOPPING",sicknessRules.empty("STOPPING"));var next=sicknessRules.stop(before,s.stats,points);if(next.equals(before))return;
        var all=new TreeMap<>(s.sickness.states());all.put("STOPPING",next);s.sickness=new SicknessState(System.currentTimeMillis(),all);refreshStats(s);savePlayerState(s);bulletStops++;
    }
    private long bulletStops;
    private final Map<String,Long> playerDamageDecisions=new HashMap<>();
    private boolean deniedPlayerDamage(String reason){
        playerDamageDecisions.merge(reason,1L,Long::sum);
        return false;
    }
    private boolean damage(Session attacker,DeathSource cause,String killerName,AreaRelations.Actor owner,Session victim,float amount,double[] source,double[] impact,double[] impulse,boolean head){return damage(attacker,cause,killerName,owner,victim,amount,source,impact,impulse,head,null);}
    private boolean damage(Session attacker,DeathSource cause,String killerName,AreaRelations.Actor owner,Session victim,float amount,double[] source,double[] impact,double[] impulse,boolean head,PlateShot bullet){
        if(attacker!=null&&attacker.gameplayMode!=PlayerRules.Mode.STALKER)return deniedPlayerDamage("attackerMode");
        if(victim.gameplayMode!=PlayerRules.Mode.STALKER)return deniedPlayerDamage("targetMode");
        if(victim.hp<=0)return deniedPlayerDamage("dead");
        if((victim.inBase||victim.greenUntil!=0)&&(owner!=null||GreenZone.attack(cause))||attacker!=null&&attacker!=victim&&attacker.inBase)return deniedPlayerDamage("greenZone");
        if(!Float.isFinite(amount)||amount<=0)return deniedPlayerDamage("zeroDamage");
        if(owner!=null&&!areaRelations.allowsPlayerDamage(allianceState.friendlyFire(),owner,areaActor(victim)))return deniedPlayerDamage("allied");
        boolean fell=false;
        ArmourPlates.Hit held=null;
        if(bullet!=null&&victim.plate!=null&&(victim.plateReady==0||System.nanoTime()-victim.plateReady>=0)){
            held=ArmourPlates.absorb(bullet.raw(),victim.plate,bullet.shot());
            if(held.absorbed()>0){
                plateHits++;amount*=(float)(1-bullet.part()*(1-held.through()));
                if(care.wear&&!administrator(victim)){addWear(victim,ItemCare.ARMOUR,0,held.plate().lost()-victim.plate.lost());victim.plate=held.plate();if(held.broken())platesBroken++;}
            }else held=null;
        }
        float absorbed=held==null?0:(float)held.absorbed();boolean broken=held!=null&&held.broken();
        playerDamageDecisions.merge("applied",1L,Long::sum);if(cause!=null)addWear(victim,ItemCare.ARMOUR,care.armourPoints(cause.key(),amount));
        enqueueOrRetire(victim,source==null?ScreenEffectPackets.indirectInjury():GamePackets.receivedDamage(source,absorbed>0));float applied=Math.min(victim.hp,amount);victim.hp=Math.max(0,victim.hp-amount);if(cause==null||!cause.contamination()){victim.lastDamage=System.nanoTime();victim.damageWall=System.currentTimeMillis();}if(victim.hp==0){String by=owner!=null&&!owner.character().equals(character(victim))?killerName:null,side=owner==null?"":owner.faction();fell=knockDown(victim,new Knockdown.Blow(cause,by,side,attacker==null?null:character(attacker)),head);if(!fell)playerDeath(victim,attacker,cause,by,side,impact,impulse);}vitals(victim);
        long cry=System.nanoTime();if(victim.hp==0&&!fell)heard(victim,"stalcraft:damage.death",true);else if(source!=null&&cry-victim.cried>=400_000_000L){victim.cried=cry;heard(victim,"stalcraft:damage.hit",true);}
        react(victim,Reactions.channel(cause));boolean down=fell;if(attacker!=null&&sessions.get(attacker.address)==attacker)enqueueOrRetire(attacker,GamePackets.hit(head,applied,victim.hp==0,down,absorbed,broken));
        return true;
    }
    private boolean vitalsPending(UUID id){return medicineCommits.containsKey(id)||deathCommits.containsKey(id)||areaHealCommits.containsKey(id)||pulseCommits.containsKey(id)||reviveCommits.containsKey(id)||reviveChecks.containsKey(id);}
    private void publishVitals(VitalsTask task,VitalsReceipt receipt,CharacterLocations.PlayerState state){task.save=locations.commitVitals(task.id,receipt,state);locations.releaseVitals(task.id);task.held=false;}
    private void completeVitals(VitalsTask task,Map<UUID,VitalsTask> tasks){if(task.held)locations.releaseVitals(task.id);tasks.remove(task.id,task);task.finished.run();}
    private void advanceVitals(){
        for(var tasks:List.of(medicineCommits,deathCommits,areaHealCommits,pulseCommits,reviveCommits))for(VitalsTask task:new ArrayList<>(tasks.values()))if(task.save!=null&&task.save.isDone()){
            try{task.save.join();vitalsCommits++;}catch(CompletionException error){vitalsCommitFailures++;if(!closed&&sessions.get(task.session.address)==task.session)remove(task.session);}
            completeVitals(task,tasks);
        }
    }
    private void clearDeathEffects(Session victim){
        var pulseScope=pulseScope(character(victim));var pulseBefore=victim.pulses.effects(Long.MIN_VALUE);victim.pulses=victim.pulses.onDeath(pulseScope.live(),pulseScope.eligible());if(!pulseBefore.isEmpty())sendPulseEffects(victim,pulseBefore,List.of());
        clearSickness(victim);var change=victim.effects.onDeath();victim.effects=change.after();refreshStats(victim);if(!change.removed().isEmpty())sendEffects(victim,change.removed(),List.of());
        UUID id=character(victim);if(deathCommits.containsKey(id))return;
        locations.holdVitals(id);VitalsTask task=new VitalsTask(id,victim,()->{});deathCommits.put(id,task);
        inventories.clearEffectsOnDeath(id,playerState(victim),receipt->{publishVitals(task,receipt,playerState(victim));fallen.put(id,new Fallen(victim,victim.pos.clone(),System.currentTimeMillis()+20_000));},error->{vitalsCommitFailures++;completeVitals(task,deathCommits);},pulseScope.live(),pulseScope.eligible(),victim.grenadeDeath,victim.deathReport);
    }
    private void corpseDespawn(CorpseLifecycle.Corpse<Recipient> corpse){if(corpse==null)return;if(searchable.remove(corpse.entity())!=null)loot.bodyGone(corpse.entity());CorpseDonor donor=corpseDonors.remove(corpse.entity());byte[] frame=Wire.frame(2028,Wire.bytes(out->out.writeInt(corpse.entity())));if(donor!=null){retainedDonors.remove(donor.entity());frame=Wire.concat(frame,Wire.frame(2028,Wire.bytes(out->out.writeInt(donor.entity()))));if(donor.release())entityIds.release(donor.entity());}for(Recipient target:corpse.recipients()){Session viewer=sessions.get(target.address());if(viewer!=null&&viewer.ready&&viewer.incarnation.equals(target.incarnation())){if(donor!=null)removeScale(viewer,donor.entity());enqueueOrRetire(viewer,frame);}}}
    private void playerDeath(Session victim,Session killer,DeathSource cause,String killerName,String faction,double[] impact,double[] impulse){
        if(loot!=null)loot.close(victim);boolean crawled=victim.knock.dead();
        victim.deathReport=new DeathSource.Report(cause,killerName,faction);
        byte[] dyingPose=animation(victim);double[] dyingPosition=victim.pos.clone(),dyingVelocity=victim.velocity.clone();float dyingYaw=victim.yaw,dyingPitch=victim.pitch;
        victim.reactions.clear();releaseAnomalies(victim);deaths++;victim.grenadeDeath=UUID.randomUUID();victim.life++;victim.deathGeneration++;victim.deadUntil=System.nanoTime()+CorpseLifecycle.RESPAWN_NANOS;victim.damageWall=System.currentTimeMillis();victim.reloadAt=0;victim.swing=null;
        List<Session> recipients=sessions.values().stream().filter(viewer->viewer.ready).toList();var added=corpses.create(System.nanoTime(),recipients.stream().map(viewer->new Recipient(viewer.address,viewer.incarnation)).toList());corpseDespawn(added.evicted());var corpse=added.corpse();victim.lastCorpse=corpse;ItemStack armor=inventory(victim).at(new Inventory.Address(0,1,0));
        // All ready viewers currently own this source model; snapshot precedes its zero-HP delta.
        for(Session viewer:recipients){byte[] pose=viewer==victim?new byte[0]:GamePackets.movement(tick,victim.entity,dyingPosition,dyingYaw,dyingPitch,dyingPose);enqueueOrRetire(viewer,Wire.concat(pose,GamePackets.corpse(corpse.entity(),viewer==victim?0:victim.entity,victim.grant.name(),dyingPosition,PlayerAnimationPackets.bodyHeading(dyingPose,dyingYaw),dyingVelocity,impact,impulse,armor,null,victim.characterScale)));}
        if(loot!=null){var mates=squads.members(squadPlayer(victim));for(Session viewer:recipients)if(viewer==victim||mates.contains(viewer.incarnation))enqueueOrRetire(viewer,GamePackets.deathWaypoint(viewer==victim,dyingPosition));}
        if(crawled)knockState(victim);
        recallFpv(victim);victim.handOverride=null;victim.visualHand=-1;victim.animation.reset();clearDeathEffects(victim);
        if(killerName!=null&&killer!=null&&sessions.get(killer.address)==killer)enqueueOrRetire(killer,GamePackets.killNotification(victim.grant.name()));
        if(killerName!=null){byte[] feed=GamePackets.killFeed(victim.grant.name(),killerName);for(Session viewer:recipients)enqueueOrRetire(viewer,feed);}
        enqueueOrRetire(victim,Wire.concat(GamePackets.respawnOptions(),victim.deathReport.packet(victim.grant.name(),victim.pos)));enqueueOrRetire(victim,GamePackets.attributes(++tick,0,Map.of(201,new byte[]{0})));
    }
    // severe injury before death
    private Knockdown.Rules knockRules=Knockdown.Rules.DEFAULT;private final Map<Integer,Double> knockItems=new TreeMap<>();private long knockdowns,knockLifted,knockInjected;
    private boolean knockDown(Session s,Knockdown.Blow blow,boolean head){
        long now=System.currentTimeMillis();if(!s.knock.possible(blow.cause(),head,now)||piloting(s)||vehicles.driving(s)!=null)return false;
        if(loot!=null)loot.close(s);
        if(s.reloadAt!=0)enqueue(s,0,Wire.dynamic("365014982",new byte[0]));s.reloadAt=0;s.swing=null;s.grenadeUse.cancel();aim(s,false);
        s.knock.fall(blow,now);s.posture.set(Knockdown.POSTURE,s.posture.locomotion());s.hp=s.maxHp;knockdowns++;knockState(s);
        int item=injector(s);enqueueOrRetire(s,Wire.concat(GamePackets.attributes(++tick,0,Knockdown.items(item,item==0?0:inventories.countFactory(character(s),item))),s.knock.countdown()));
        return true;
    }
    private void knockState(Session s){int now=++tick;var state=s.knock.attributes();for(Session viewer:List.copyOf(sessions.values()))if(viewer.ready)enqueueOrRetire(viewer,GamePackets.attributes(now,viewer==s?0:s.entity,state));}
    /** For somebody who has just been shown this player. */
    private byte[] knockShown(Session s){return s.knock.down()?GamePackets.attributes(tick,s.entity,s.knock.attributes()):new byte[0];}
    private int injector(Session s){for(int item:knockItems.keySet())if(inventories.countFactory(character(s),item)>0)return item;return 0;}
    private void standUp(Session s,double health){
        s.knock.up(System.currentTimeMillis());s.posture.set(7,Knockdown.POSTURE);s.hp=(float)Math.max(1,s.maxHp*health);s.lastDamage=System.nanoTime();knockState(s);vitals(s);
    }
    /** Nobody helped in time, or the player gave up. */
    private void bleedOut(Session s){
        var blow=s.knock.blow();Session killer=blow.attacker()==null?null:sessions.values().stream().filter(k->k.ready&&k.grant!=null&&character(k).equals(blow.attacker())).findFirst().orElse(null);
        s.hp=0;playerDeath(s,killer,blow.cause(),blow.name(),blow.faction(),null,new double[3]);vitals(s);
    }
    private static boolean mayLift(Session helper,Session s){return helper!=s&&helper.ready&&helper.hp>0&&!helper.respawning&&helper.teleport==null&&!helper.knock.down()&&s.teleport==null&&distance(helper.pos,s.pos)<=Knockdown.REACH;}
    private void advanceKnockdown(Session s){
        if(!s.knock.down())return;long now=System.currentTimeMillis();
        if(s.knock.over(now)){bleedOut(s);return;}
        UUID by=s.knock.lifter();if(by==null)return;
        if(sessions.values().stream().noneMatch(h->h.grant!=null&&by.equals(character(h))&&mayLift(h,s))){s.knock.drop();knockState(s);}
        else if(s.knock.lifted(now)){knockLifted++;standUp(s,knockRules.liftedHealth());}
    }
    private void knockRequest(Session s,int id,byte[] body)throws IOException{
        long now=System.currentTimeMillis();if(s.hp<=0||s.respawning)return;
        switch(id){
            case Knockdown.LIFT_ID->{
                if(body.length!=4)throw new IOException("revive_request_size");int entity=ByteBuffer.wrap(body).getInt();
                UUID helper=character(s);
                for(Session other:sessions.values())if(helper.equals(other.knock.lifter()))return;
                for(Session target:sessions.values())if(target.ready&&target.entity==entity&&mayLift(s,target)&&target.knock.lift(character(s),s.grant.name(),now)){knockState(target);break;}
            }
            case Knockdown.STOP_ID->{for(Session target:List.copyOf(sessions.values()))if(character(s).equals(target.knock.lifter())){
                if(mayLift(s,target)&&target.knock.released(now)){knockLifted++;standUp(target,knockRules.liftedHealth());}else{target.knock.drop();knockState(target);}
            }}
            case Knockdown.GIVE_UP_ID->{if(s.knock.down())bleedOut(s);}
            case Knockdown.HELP_ID->{if(s.knock.help(now))knockState(s);}
            case Knockdown.ITEM_START_ID->{if(!s.injecting&&s.knock.down()&&injector(s)!=0&&s.knock.item(now))knockState(s);}
            case Knockdown.ITEM_STOP_ID->{if(!s.injecting&&s.knock.itemStop())knockState(s);}
            case Knockdown.ITEM_USE_ID->{
                int item=injector(s);if(s.injecting||item==0||!s.knock.itemReady(now))return;s.injecting=true;long life=s.life;
                inventories.takeFactory(character(s),item,1,plan->{s.injecting=false;
                    if(!closed&&sessions.get(s.address)==s){inventoryChanged(s,plan,()->{});if(s.life==life&&s.knock.down()){knockInjected++;standUp(s,knockItems.get(item));}}},
                    error->{s.injecting=false;if(sessions.get(s.address)==s&&s.knock.itemStop())knockState(s);});
            }
            default->{} // searching a wounded player is not supported
        }
    }
    private void requestRespawn(Session s,byte[] body)throws IOException{var in=Wire.input(body);if(!in.readUTF().equals("spawn")||in.available()!=0)throw new IOException("invalid_respawn_destination");if(s.hp>0||s.respawning)return;if(System.nanoTime()-s.deadUntil<0){respawnCooldowns++;return;}if(inventories.busy(character(s))||vitalsPending(character(s)))return;if(s.teleport!=null)s.teleport.respawnRequested=true;else beginRespawn(s);}
    /** Reward category of a killed bot: mutant, zombie, stalker, or null. */
    private String killKind(String id){if(szserver.client.MobVisuals.species(id)!=null)return "mutant";return living==null?null:living.kind(id);}
    // native trade window
    /** Rouble wallet: attribute "money" (387), i64 on the player entity. */
    private byte[] moneyAttribute(long balance){return GamePackets.attributes(++tick,0,Map.of(387,Wire.bytes(o->o.writeLong(balance))));}
    private void pushMoney(UUID character,long balance){for(Session s:sessions.values())if(s.ready&&s.grant!=null&&character.equals(s.grant.characterId()))enqueue(s,0,moneyAttribute(balance));}
    private static final Set<Integer> VENDOR_TRACE_NOISE=Set.of(815,10203,1356,1131,1114,1570,1772);
    private void traceVendor(Session s,int id,byte[] body){
        if(VENDOR_TRACE_NOISE.contains(id))return; // movement, look and ping
        int seen=vendorTraceCounts.merge(id,1,Integer::sum);if(seen>12)return;
        String hex=HexFormat.of().formatHex(body,0,Math.min(body.length,96));vendorTrace.addLast(id+" len="+body.length+" "+hex);while(vendorTrace.size()>60)vendorTrace.removeFirst();
    }
    /** C2S 1989: use near entities. Opens the trade window of a trader in reach. */
    private void useEntities(Session s,byte[] body)throws IOException{
        var in=Wire.input(body);int n=in.readInt();if(n<0||n>64)throw new IOException("use_entities_size");Set<Integer> ids=new HashSet<>();for(int i=0;i<n;i++)ids.add(in.readInt());
        if(s.hp<=0||ids.isEmpty())return;
        World.View best=null;int bestEntity=0;double bestDistance=4.5;
        for(World.View bot:world.snapshot().entities()){
            Integer entity=botEntities.get(botKey(bot));if(entity==null||!ids.contains(entity)||bot.health()<=0||living.traderOf(bot.id())==null)continue;
            double d=Math.hypot(Math.hypot(bot.x()-s.pos[0],bot.z()-s.pos[2]),bot.y()-s.pos[1]);if(d<bestDistance){bestDistance=d;best=bot;bestEntity=entity;}
        }
        useCalls++;lastUse=ids+" near="+nearestTrader(s);
        if(best==null)return;
        openTrader(s,best,bestEntity);
    }
    /** PacketCFCheckNpcsAvailability {i32 n; n * i32 entity}, about once per second; answered with 332. */
    private void npcAvailability(Session s,byte[] body)throws IOException{
        if(body.length<4||body.length>4+4*512||body.length%4!=0)throw new IOException("npc_availability_size");
        var in=ByteBuffer.wrap(body);int count=in.getInt();if(count!=in.remaining()/4)throw new IOException("npc_availability_count");
        var asked=new LinkedHashMap<Integer,Boolean>();for(int n=0;n<count;n++)asked.put(in.getInt(),false);if(asked.isEmpty())return;
        for(World.View bot:world.snapshot().entities()){Integer entity=botEntities.get(botKey(bot));if(entity!=null&&bot.health()>0&&living.traderOf(bot.id())!=null)asked.replace(entity,true);}
        enqueue(s,0,Traders.availability(asked));
    }
    /** "Talk" on an NPC arrives as the pickup packet 1583 with its entity id. */
    private boolean talkTrader(Session s,int target){
        for(World.View bot:world.snapshot().entities()){
            Integer entity=botEntities.get(botKey(bot));if(entity==null||entity!=target||living.traderOf(bot.id())==null)continue;
            useCalls++;lastUse="talk "+target+" near="+nearestTrader(s);
            if(s.hp<=0||bot.health()<=0)return true;
            double d=Math.hypot(Math.hypot(bot.x()-s.pos[0],bot.z()-s.pos[2]),bot.y()-s.pos[1]);
            if(d>6){enqueue(s,0,GamePackets.chat("Подойдите ближе к торговцу."));return true;}
            if(dialogsEnabled)openDialog(s,bot,entity);else openTrader(s,bot,entity);return true;
        }
        return false;
    }
    private String nearestTrader(Session s){
        String out="none";double d=Double.MAX_VALUE;
        for(World.View bot:world.snapshot().entities()){if(living.traderOf(bot.id())==null)continue;double x=Math.hypot(Math.hypot(bot.x()-s.pos[0],bot.z()-s.pos[2]),bot.y()-s.pos[1]);if(x<d){d=x;out=botEntities.get(botKey(bot))+"@"+Math.round(x*10)/10.0+"m";}}
        return out;
    }
    private int nextDialogId=1000;
    /** Opens the dialog (S2C 1434) of a trader or service NPC; C2S 128 returns the chosen slot. */
    private void openDialog(Session s,World.View bot,int entity){
        s.dialogEntity=entity;s.dialogBot=bot.id();s.dialogTrader=Traders.forSide(living.traderOf(bot.id()),s.faction);s.dialogNpc=Objects.toString(living.name(bot.id()),"");dialogOpened++;s.dialogSpeaker=speaker(bot,entity);s.dialogPerson=dialogues.person(s.dialogTrader==null?"":s.dialogTrader,bot.x(),bot.z());s.dialogTalk=dialogues.conversation(s.dialogNpc,bot.x(),bot.z(),s.faction);
        try{showGreeting(s,false);}
        catch(RuntimeException error){dialogError=String.valueOf(error.getMessage());s.dialogId=0;s.dialogBot=null;openTrader(s,bot,entity);}
    }
    private static final int SLOT_BARTER=2,SLOT_HANDIN=3,SLOT_PARCEL=4,SLOT_ASK=5,SLOT_TALK=6,SLOT_STANDING=7,SLOT_BACK=8,SLOT_LEAVE=99;
    private Dialogues dialogues;private int dialogPages;private boolean dialogVoices;
    /**
     * replace = next page of an open dialog. The Rust client appends it and unlocks the answers itself;
     * the kit client keeps its click lock on an in-place update, so its window is closed first.
     */
    private void showDialog(Session s,boolean replace,String menu,String text,List<DialogPackets.Option> options,Map<Integer,DialogPackets.Decoration> deco){showDialog(s,replace,menu,text,options,deco,null);}
    private void showDialog(Session s,boolean replace,String menu,String text,List<DialogPackets.Option> options,Map<Integer,DialogPackets.Decoration> deco,String[] voice){
        if(nextDialogId>=Integer.MAX_VALUE-1)nextDialogId=1000;
        s.dialogId=++nextDialogId;s.dialogMenu=menu;String name=living.name(s.dialogBot);if(replace)dialogPages++;
        byte[] open=DialogPackets.openPacket(DialogPackets.open(s.dialogEntity,false,new DialogPackets.Dialog(s.dialogId,"",text.replace("\n","\\n"),name==null?"":name,options,dialogVoices||s.rust?voice:null),deco,DialogPackets.Camera.DEFAULT));
        if(replace&&!s.rust){s.dialogReplacedAt=System.currentTimeMillis();enqueue(s,0,Wire.concat(DialogPackets.closePacket(),open));}else enqueue(s,0,open);
    }
    private static DialogPackets.Option option(int slot,String title,int type){return DialogPackets.Option.of(slot,title,type);}
    private WorldLoot worldLoot;private boolean lootStackToast;private String lootToastError="";
    private int traderConfigIds=-1;private String barterSample;
    private boolean allowedTrader(Session s,Traders.Stock stock){return stock.serves(s.faction);}
    private static final int SLOT_SERVICE=7;
    /** Answers of a conversation (Dialogues.Conversation) use the slots from SLOT_REPLY on. The client lists answers by slot, so rumours and the way out come after them. */
    private static final int SLOT_REPLY=20,SLOT_RUMOURS=80,MAX_ANSWERS=6;
    /** A bystander without a conversation gets no F prompt. */
    private boolean hasWords(World.View bot){return Services.of(living.traderOf(bot.id()))!=Services.PERSON||dialogues.conversation(Objects.toString(living.name(bot.id()),""),bot.x(),bot.z(),null)!=null;}
    /** The NPCs with a map icon: all but the bystanders. */
    private List<LivingWorld.TraderSpot> serviceSpots(){return java.util.stream.Stream.concat(living.traders().stream(),deliveries==null?java.util.stream.Stream.empty():deliveries.couriers().stream()).filter(t->Services.of(t.trader())!=Services.PERSON).toList();}
    /** A page of the NPC's own conversation. On the first one the business of this server comes on top; quests, letters and rumours are added while there is room. */
    private void showTalk(Session s,boolean replace,String id){
        var talk=s.dialogTalk.pages().get(id);boolean start=id.equals("start");var page=new Page();var shop=new Page();if(start)business(s,shop);
        for(var r:talk.replies())if(r.to().equals("trade")){var o=shop.options.stream().filter(x->x.slot()==DialogPackets.SLOT_TRADE).findFirst().orElse(null);if(!start||o!=null)page.add(DialogPackets.SLOT_TRADE,r.text(),start?shop.deco.get(DialogPackets.SLOT_TRADE):DialogPackets.Decoration.special("trader"));}
        if(start){
            for(var o:shop.options)if(page.options.stream().noneMatch(x->x.slot()==o.slot())){page.options.add(o);if(shop.deco.containsKey(o.slot()))page.deco.put(o.slot(),shop.deco.get(o.slot()));}
            handInOption(s,page.options,page.deco);questOptions(s,page);
        }
        String leave="Мне пора идти.";int n=0;
        for(var r:talk.replies()){int slot=SLOT_REPLY+n++;if(r.to().equals("leave"))leave=r.text();else if(!r.to().equals("trade")&&page.options.size()<MAX_ANSWERS-1)page.add(slot,r.text(),null);}
        if(start&&page.options.size()<MAX_ANSWERS-1&&!dialogues.rumours(s.dialogPerson).isEmpty())page.add(SLOT_RUMOURS,"Что слышно?",DialogPackets.Decoration.of(DialogPackets.ICON_RUMOURS));
        page.leave(leave);s.dialogTalkPage=id;
        if(start&&!replace)baseSounds.talk(s.dialogSpeaker,s,(v,frame)->enqueue((Session)v,0,frame),System.currentTimeMillis());
        showPage(s,replace,start?"greet":"reply",talk.text(),page);
    }
    private boolean talkReply(Session s,int slot){
        if(s.dialogTalk==null)return false;var talk=s.dialogTalk.pages().get(s.dialogTalkPage);int n=slot-SLOT_REPLY;
        if(talk==null||n<0||n>=talk.replies().size()||!s.dialogTalk.pages().containsKey(talk.replies().get(n).to()))return false;
        showTalk(s,true,talk.replies().get(n).to());return true;
    }
    /** One dialog page: answers in slot order, at most six are shown. */
    private static final class Page{
        final List<DialogPackets.Option> options=new ArrayList<>();final Map<Integer,DialogPackets.Decoration> deco=new HashMap<>();
        Page add(int slot,String title,DialogPackets.Decoration picture){options.add(option(slot,title,slot==SLOT_LEAVE?DialogPackets.QUIT:DialogPackets.ROLE));if(picture!=null)deco.put(slot,picture);return this;}
        Page leave(String title){return add(SLOT_LEAVE,title,DialogPackets.Decoration.of(DialogPackets.ICON_CLOSE_DIALOG));}
    }
    private void showPage(Session s,boolean replace,String menu,String text,Page page){showDialog(s,replace,menu,text,page.options,page.deco);}
    private void voice(Session s,Dialogues.Line line){if(line!=null&&line.sound()!=null&&s.dialogSpeaker!=null)baseSounds.line(s.dialogSpeaker,s,line.sound(),line.ms()>0?line.ms():2500,(v,frame)->enqueue((Session)v,0,frame),System.currentTimeMillis());}
    /** Thanks line after a deal, in the voice of the base. */
    private void thank(Session s){long now=System.currentTimeMillis();if(s.dialogPerson==null||now-s.thankedAt<8000)return;s.thankedAt=now;voice(s,dialogues.any("thanks",s.dialogPerson.faction()));}
    /** The faction this trader keeps to when the player is not of it, else null. */
    private String refusal(Session s){
        if(Services.of(s.dialogTrader)!=null)return null;
        try{var stock=traders.stock(s.dialogTrader);return allowedTrader(s,stock)?null:Traders.allianceName(stock.alliance());}catch(RuntimeException e){return null;}
    }
    /** What this NPC does: adds the answers for it and returns a line of speech about it. */
    private String business(Session s,Page page){
        var service=Services.of(s.dialogTrader);
        if(service!=null){
            String first=switch(service){case DELIVERY,RECEIVER->null;case REPAIR->"Почини снаряжение.";case RESEARCH->"Изучи артефакт.";case AUCTION->"Хочу выставить лот.";case MAIL->"Хочу отправить посылку.";case CONTRACTS,QUEST,PERSON->null;};
            if(first!=null)page.add(DialogPackets.SLOT_TRADE,first,DialogPackets.Decoration.special(service.icon));
            if(service==Services.MAIL)page.add(SLOT_PARCEL,"Для меня ничего нет?",DialogPackets.Decoration.special("mail"));
            return service.greeting();
        }
        int type;Traders.Stock stock=null;try{stock=traders.stock(s.dialogTrader);type=stock.type();}catch(RuntimeException e){type=0;}
        if(stock!=null&&stock.empty())return "Сейчас предложить нечего.";
        boolean barterOnly=stock!=null&&stock.sold().isEmpty()&&stock.bought().isEmpty()&&!stock.barters().isEmpty();
        page.add(DialogPackets.SLOT_TRADE,barterOnly?"Давай меняться.":type==1?"Есть хабар на продажу.":"Давай глянем, что ты продаешь.",DialogPackets.Decoration.special(barterOnly?"gunarmortrader":"trader"));
        if(!barterOnly&&treeEnabled&&stock!=null&&!stock.barters().isEmpty()&&traders.treeTrader(s.dialogTrader)!=null)page.add(SLOT_BARTER,"Давай меняться.",DialogPackets.Decoration.special("barter"));
        return type==1?"Хабар принёс? Показывай, что есть — цену дам честную.":type==3?"Снаряга, патроны, аптечки — всё за рубли. Чего надо?":"Торговать будем или так, поболтать зашёл?";
    }
    /** First page. again = the player came back from another page. */
    private void showGreeting(Session s,boolean again){
        if(deliveries!=null){
            var guest=Services.of(s.dialogTrader);
            if(guest==Services.DELIVERY){showPage(s,again,"courier",deliveries.say("offer"),new Page().add(DialogPackets.SLOT_TRADE,deliveries.say("offerYes"),DialogPackets.Decoration.special("question")).leave(deliveries.say("offerNo")));return;}
            if(guest==Services.RECEIVER){receiverPage(s,again);return;}
        }
        var who=s.dialogPerson;var page=new Page();String denied=refusal(s);
        if(denied!=null){
            var no=dialogues.any("refusal",who.faction());voice(s,no);
            showPage(s,again,"denied",(no==null?"":no.text()+"\n")+Dialogues.narrated("Торгует только с группировкой «"+denied+"»."),new Page().leave("Понял, ухожу."));return;}
        if(s.dialogTalk!=null){showTalk(s,again,"start");return;}
        String speech=business(s,page);
        handInOption(s,page.options,page.deco);int before=page.options.size();questOptions(s,page);boolean errands=page.options.size()>before;
        if(!dialogues.answers(who).isEmpty()&&(!errands||page.options.size()<4))page.add(SLOT_ASK,"Хочу кое-что спросить.",DialogPackets.Decoration.special("question"));
        if(!dialogues.rumours(who).isEmpty())page.add(SLOT_TALK,"Что слышно?",DialogPackets.Decoration.of(DialogPackets.ICON_RUMOURS));
        page.leave("Мне пора идти.");
        var hello=again?null:dialogues.any("greeting",who.faction());
        if(hello!=null)voice(s,hello);else if(!again)baseSounds.talk(s.dialogSpeaker,s,(v,frame)->enqueue((Session)v,0,frame),System.currentTimeMillis());
        showPage(s,again,"greet",hello==null?speech:hello.text()+"\n"+speech,page);
    }
    /** Pages behind the greeting; false when the click belongs elsewhere. */
    private boolean talkPage(Session s,String menu,int slot){
        var who=s.dialogPerson;if(who==null)return false;
        if(slot==SLOT_BACK){showGreeting(s,true);return true;}
        if((menu.equals("greet")||menu.equals("reply"))&&slot>=SLOT_REPLY&&slot!=SLOT_RUMOURS)return talkReply(s,slot);
        if(slot==SLOT_RUMOURS)slot=SLOT_TALK;
        if(questPage(s,menu,slot))return true;
        if(menu.equals("greet")&&slot==SLOT_PARCEL){
            if(post!=null&&post.unread(character(s))>0){showPage(s,true,"parcel",Dialogues.narrated("Для вас есть письма. Прочитать их можно в меню паузы, вложения отдаёт курьер."),new Page().add(DialogPackets.SLOT_TRADE,"Давай сюда.",DialogPackets.Decoration.special("mail")).add(SLOT_BACK,"Вернемся к делу.",null).leave("Мне пора идти."));return true;}
            showPage(s,true,"excuse",Objects.toString(dialogues.excuse(),"Пусто. Заходи завтра."),new Page().add(SLOT_BACK,"Вернемся к делу.",null).leave("Ладно, зайду завтра."));return true;}
        if(slot==SLOT_ASK&&(menu.equals("greet")||menu.equals("answer"))){
            var page=new Page();int n=0;for(var a:dialogues.answers(who))if(++n<=5)page.add(n,a.question(),DialogPackets.Decoration.special("question"));
            showPage(s,true,"ask","Спрашивай.",page.add(SLOT_BACK,"Вернемся к делу.",null));return true;}
        if(menu.equals("ask")&&slot>=1&&slot<=Math.min(5,dialogues.answers(who).size())){
            showPage(s,true,"answer",Dialogues.narrated(dialogues.answers(who).get(slot-1).text()),new Page().add(SLOT_ASK,"Еще вопрос.",DialogPackets.Decoration.special("question")).add(SLOT_BACK,"Вернемся к делу.",null).leave("Мне пора идти."));return true;}
        if(slot==SLOT_TALK&&(menu.equals("greet")||menu.equals("talk")||menu.equals("standing"))){
            var line=dialogues.rumour(who,s.heard);if(line==null)return false;
            String standing=menu.equals("standing")?null:dialogues.reputation(who,1);var page=new Page().add(SLOT_TALK,"А еще?",DialogPackets.Decoration.of(DialogPackets.ICON_RUMOURS));
            if(standing!=null)page.add(SLOT_STANDING,"А обо мне что говорят?",DialogPackets.Decoration.special("base"));page.add(SLOT_BACK,"Вернемся к делу.",null).leave("Мне пора идти.");
            voice(s,line);showDialog(s,true,"talk",line.shown(),page.options,page.deco,line.voice());return true;}
        if(menu.equals("talk")&&slot==SLOT_STANDING){
            String text=dialogues.reputation(who,reputation.level(character(s),who.base()));if(text==null)return false;
            showPage(s,true,"standing",Dialogues.narrated(text),new Page().add(SLOT_TALK,"А еще что слышно?",DialogPackets.Decoration.of(DialogPackets.ICON_RUMOURS)).add(SLOT_BACK,"Вернемся к делу.",null).leave("Мне пора идти."));return true;}
        if(menu.equals("recordings")&&slot<=3){s.dialogRecording+=slot==1?1:slot==2?-1:0;showRecording(s,true);return true;}
        return false;
    }
    /** Admin: plays the dialog recordings of this NPC, one per page. */
    private void showRecording(Session s,boolean replace){
        var all=s.dialogPerson.recordings();int n=s.dialogRecording=Math.floorMod(s.dialogRecording,all.size());var r=all.get(n);
        var page=new Page().add(1,"Дальше.",null).add(2,"Назад.",null).add(3,"Еще раз.",null).leave("Хватит.");
        showDialog(s,replace,"recordings",Dialogues.narrated("Запись "+(n+1)+" из "+all.size()+" ("+r.stage()+")\n"+r.event().substring(r.event().lastIndexOf('/')+1)),page.options,page.deco,new String[]{r.bank(),r.event(),"raw"});
    }
    /** Hand-in for contracts that were taken from a trader, not from a board. */
    private void handInOption(Session s,List<DialogPackets.Option> options,Map<Integer,DialogPackets.Decoration> deco){
        int ready=contracts==null?0:readyContracts(character(s),s.dialogTrader);if(ready==0)return;
        options.add(option(SLOT_HANDIN,"Я выполнил заказ.",DialogPackets.ROLE));deco.put(SLOT_HANDIN,new DialogPackets.Decoration(DialogPackets.ICON_COMPLETE_QUEST,null,"("+ready+")",true));
    }
    private TradePlans.Fetch fetchPlan(UUID ch,String trader) {
        var definitions = contracts.fetches(ch,trader).stream().map(a -> contracts.def(a.id))
            .filter(Objects::nonNull).toList();
        return TradePlans.select(definitions,economy::resolveItem,id->inventories.countFactory(ch,id));
    }
    private int readyContracts(UUID ch,String trader){
        return contracts.readyKills(ch,trader).size()+fetchPlan(ch,trader).orders().size();
    }
    private String contractObjective(Contracts.Def d,int progress){
        String item=null;if(!d.kill()){Integer id=economy.resolveItem(d.target());item=id==null?d.target():economy.itemName(id);}
        return Contracts.objective(d,progress,item);
    }
    private void endDialog(Session s,boolean close){if(close)enqueue(s,0,DialogPackets.closePacket());s.dialogId=0;s.dialogBot=null;s.dialogMenu="";}
    private void dialogOption(Session s,byte[] body){
        int[] click;try{click=DialogPackets.readOptionClick(body);}catch(java.io.IOException e){dialogError="bad_option";return;}
        lastDialog="option "+click[0]+"/"+click[1]+" open="+s.dialogId+" menu="+s.dialogMenu;
        if(click[0]!=s.dialogId||s.dialogBot==null){return;}
        int slot=click[1];String menu=s.dialogMenu;
        if(slot==SLOT_LEAVE){endDialog(s,false);return;} // the client closes the window itself
        World.View bot=null;for(World.View v:world.snapshot().entities())if(v.id().equals(s.dialogBot)){bot=v;break;}
        if(bot==null){endDialog(s,true);enqueue(s,0,GamePackets.chat("Торговец ушёл."));return;}
        double d=Math.hypot(Math.hypot(bot.x()-s.pos[0],bot.z()-s.pos[2]),bot.y()-s.pos[1]);
        if(d>8){endDialog(s,true);enqueue(s,0,GamePackets.chat("Подойдите ближе к торговцу."));return;}
        try{
            if((menu.equals("greet")||menu.equals("reply"))&&slot==DialogPackets.SLOT_TRADE){int entity=s.dialogEntity;endDialog(s,true);dialogTrades++;openTrader(s,bot,entity,false);return;}
            if(menu.equals("greet")&&slot==SLOT_BARTER){int entity=s.dialogEntity;endDialog(s,true);dialogTrades++;openTrader(s,bot,entity,true);return;}
            if(contracts!=null&&menu.equals("greet")&&slot==SLOT_HANDIN&&readyContracts(character(s),s.dialogTrader)>0){String trader=s.dialogTrader;endDialog(s,true);handInContracts(s,trader);return;}
            if(menu.equals("parcel")&&slot==DialogPackets.SLOT_TRADE){int entity=s.dialogEntity;endDialog(s,true);openTrader(s,bot,entity,false);return;}
            if(deliveryPage(s,menu,slot))return;
            if(talkPage(s,menu,slot))return;
            endDialog(s,true);
        }catch(RuntimeException error){dialogError=String.valueOf(error.getMessage());endDialog(s,true);}
    }
    private void contractToast(Session s,Contracts.Def d,String message){
        long now=System.currentTimeMillis();
        enqueue(s,0,NativeSocialPackets.notification(new Notices.Notice(d.title(),message,"quest_white",null,0),now,Contracts.toastId(character(s),d.id())));noticesSent++;
    }
    // notice boards
    private boolean boardsEnabled;private int boardsShown,boardsTaken,boardsRefused,boardRewards;private String boardError="";
    /** Opens the contract window when the used map object is a notice board. */
    private boolean boardUse(Session s,UUID object){
        var board=NoticeBoards.of(object);if(board==null||contracts==null)return false;
        if(!NoticeBoards.reach(board,s.pos)){enqueue(s,0,GamePackets.chat("Подойдите ближе к доске объявлений."));return true;}
        if(!boardsEnabled){enqueue(s,0,GamePackets.chat("Доска объявлений не работает: "+boardError));return true;}
        boardHandIn(s,board);showBoard(s,board);return true;
    }
    private void showBoard(Session s,NoticeBoards.Board board){
        UUID ch=character(s);var places=contracts.board(ch,board.place(),NoticeBoards.side(s.faction),System.currentTimeMillis());boardsShown++;
        enqueue(s,0,Wire.dynamic(ContractPackets.LIST,NoticeBoards.window(board,reputation.base(board.place())==null?0:reputation.level(ch,board.place())-1,places,contracts.active(ch).size()>=contracts.maxActive(),contracts.tooMany(),
            p->{var d=p.def();String text=d.text()+(d.text().isEmpty()?"":" ")+contractObjective(d,p.active()==null?0:p.active().progress)+".";return d.kill()?text:text+" Сдать здесь же, на доске.";},
            p->living.wantedAt(contractKey(ch,p.def())),name->{Integer id=economy.resolveItem(name);return id==null?-1:id;},p->reputation.taskPoints(board.place(),p.weekly()))));
    }
    private void boardAnswer(Session s,int id,byte[] body)throws IOException{
        if(deliveryAnswer(s,id,body)||id==ContractPackets.DROP||contracts==null||!boardsEnabled)return;
        NoticeBoards.Board board;
        if(id==ContractPackets.REQUEST){String asked=ContractPackets.requestedBoard(body);board=asked.startsWith("board:")?NoticeBoards.of(asked.substring(6)):null;if(NoticeBoards.reach(board,s.pos))showBoard(s,board);return;}
        UUID slot=id==ContractPackets.ACCEPT?ContractPackets.accept(body,false).slot():ContractPackets.reject(body);UUID ch=character(s);String side=NoticeBoards.side(s.faction);long now=System.currentTimeMillis();
        board=NoticeBoards.near(s.pos[0],s.pos[2],NoticeBoards.REACH);if(!NoticeBoards.reach(board,s.pos)){enqueue(s,0,GamePackets.chat("Подойдите ближе к доске объявлений."));return;}
        if(id==ContractPackets.ACCEPT){
            String error=contracts.take(ch,board.place(),side,slot,now);if(error!=null)enqueue(s,0,GamePackets.chat(error));
            else{boardsTaken++;for(var p:contracts.board(ch,board.place(),side,now))if(p.id().equals(slot)&&p.active()!=null)taken(s,p.def());boardHandIn(s,board);}
        }else{var gone=contracts.refuse(ch,board.place(),side,slot,now);boardsRefused++;
            if(gone!=null){var d=contracts.def(gone.id);if(d!=null)enqueue(s,0,Wire.dynamic(QuestPackets.TOAST_CLASS,QuestPackets.questToast("quest_failed",d.title(),QuestPackets.COMMON,Contracts.questId(d.id()),now)));
                if(s.trackedQuest==Contracts.questId(gone.id))s.trackedQuest=-1;contractDens();syncQuests(s,true);}}
        showBoard(s,board);
    }
    private void taken(Session s,Contracts.Def d){
        s.trackedQuest=Contracts.questId(d.id());contractDens();syncQuests(s,true);questsSent++;
        enqueue(s,0,Wire.dynamic(QuestPackets.TOAST_CLASS,QuestPackets.questToast("new",d.title(),QuestPackets.COMMON,Contracts.questId(d.id()),System.currentTimeMillis())));
    }
    /** Prepare all rewards before removing items. The same write includes the
     * board closures, letters and the one inventory debit for this interaction. */
    private void boardHandIn(Session s,NoticeBoards.Board board) {
        UUID ch=character(s);
        if (!market.available()) return;
        String giver="board:"+board.place();
        // Retry completed objectives left intact by a failed reward factory or disconnect.
        for (var a:contracts.readyKills(ch,giver)) boardReward(s,contracts.def(a.id));
        var batch=fetchPlan(ch,giver);
        if (batch.orders().isEmpty()) return;
        var active=contracts.active(ch);
        var orders=new ArrayList<Map<Integer,Integer>>();
        try {
            for (var d:batch.orders()) orders.add(TradePlans.reward(d,economy::resolveItem));
        } catch (RuntimeException bad) { boardFailure(s,bad.getMessage());return; }
        var rewards=new ArrayList<List<ItemStack>>();
        var letters=new ArrayList<PostOffice.Letter>();
        inventories.trade(ch,(inv,items)->{
            var debit=TradePlans.remove(inv,batch.required(),item->true);
            for (var order:orders) rewards.add(inventories.makeStacks(items,order,MailPackets.GRID_SLOTS));
            return debit;
        },market,()->{
            if (sessions.get(s.address)!=s || !ch.equals(character(s)) || !NoticeBoards.reach(board,s.pos))
                throw new IllegalArgumentException("board_out_of_range");
            var current=contracts.active(ch);
            for (var d:batch.orders()) if (contracts.def(d.id())!=d || !TradePlans.unchanged(active,current,d))
                throw new IllegalArgumentException("contract_changed");
            for (int i=0;i<rewards.size();i++)
                letters.add(finishBoard(ch,s.grant.name(),batch.orders().get(i),rewards.get(i)));
        },plan->{
            boardPaid(s,ch,batch.orders(),letters);
            inventoryChanged(s,plan,()->{if (sessions.get(s.address)==s && NoticeBoards.reach(board,s.pos)) showBoard(s,board);});
        },error->boardFailure(s,error));
    }

    private void boardFailure(Session s,String error) {
        boardError="reward: "+error;
        if (sessions.get(s.address)==s) enqueue(s,0,GamePackets.chat("Награда не выдана. Повторите сдачу на доске объявлений. "+error));
    }

    /** Kill objectives have no inventory debit. Keep them claimable if preparation fails. */
    private void boardReward(Session s,Contracts.Def d) {
        UUID ch=character(s);
        if (!market.available()) return;
        var active=contracts.active(ch);
        Map<Integer,Integer> order;
        try {order=TradePlans.reward(d,economy::resolveItem);}
        catch (RuntimeException bad) {boardFailure(s,bad.getMessage());return;}
        java.util.function.Consumer<List<ItemStack>> send=items->{
            if (sessions.get(s.address)!=s || !ch.equals(character(s)) || !market.available()
                    || contracts.def(d.id())!=d || !TradePlans.unchanged(active,contracts.active(ch),d)) return;
            var letter=finishBoard(ch,s.grant.name(),d,items);
            boardPaid(s,ch,List.of(d),List.of(letter));
        };
        if (order.isEmpty()) send.accept(List.of());
        else inventories.create(order,send,error->boardFailure(s,error));
    }

    private PostOffice.Letter finishBoard(UUID ch,String name,Contracts.Def d,List<ItemStack> items) {
        if (!contracts.finish(ch,d.id())) throw new IllegalStateException("contract_changed");
        boardRewards++;
        return post.send(null,"",ch,name,MailPackets.DAILY_REWARDS,"Награда за задание",
            "Ваша награда за задание «"+d.title()+"»",d.reward(),items,System.currentTimeMillis());
    }

    private void boardPaid(Session s,UUID ch,List<Contracts.Def> orders,List<PostOffice.Letter> letters) {
        market.confirm(()->{
            notifyMail(letters.toArray(PostOffice.Letter[]::new));
            if (sessions.get(s.address)!=s || !ch.equals(character(s))) return;
            for (var d:orders) {
                enqueue(s,0,Wire.dynamic(QuestPackets.TOAST_CLASS,QuestPackets.questToast("quest_finished",d.title(),
                    QuestPackets.COMMON,Contracts.questId(d.id()),System.currentTimeMillis())));
                enqueue(s,0,GamePackets.chat("Задание «"+d.title()+"» выполнено. Награда пришла почтой, забрать её можно у курьера на базе."));
            }
        });
        for (var d:orders) {
            var place=d.posting().place();
            var gain=reputation.add(ch,place,reputation.taskPoints(place,d.posting().weekly()));
            var steps=d.kind().equals("tasks")?List.<Contracts.Progress>of():contracts.onTask(ch);
            if (sessions.get(s.address)!=s || !ch.equals(character(s))) continue;
            if (s.trackedQuest==Contracts.questId(d.id())) s.trackedQuest=-1;
            reputationGain(s,gain);
            contractProgress(s,steps);
        }
        contractDens();
        if (sessions.get(s.address)==s && ch.equals(character(s))) syncQuests(s,true);
    }
    // New Year event: deliveries through the storm and the gift thief
    private Deliveries deliveries;private Grinch grinch;private PersonalLimits personalLimits;private String visitorError="";
    private final Map<UUID,Deliveries.Run> runs=new HashMap<>();
    /** Packs that still have to leave a backpack, with what the player wore before (null = unknown). */
    private final Map<UUID,ItemStack> strayPacks=new HashMap<>();private long deliveriesAt;
    private void prepareVisitors(Path data){
        personalLimits=new PersonalLimits(data.resolve("barter-limits.json"));
        if(regions==null||!regions.newYear())return;
        try{deliveries=new Deliveries(data.resolve("deliveries.json"));}
        catch(java.io.FileNotFoundException none){ // an edition without the event data
        }catch(Exception bad){visitorError=String.valueOf(bad);System.err.println("[deliveries] "+bad);}
        grinch=new Grinch(new Random());
        var all=new ArrayList<LivingWorld.TraderSpot>();if(deliveries!=null)all.addAll(deliveries.spots);all.addAll(grinch.spots);living.visitors(all,this::visiting);
    }
    /** Couriers stay for the event, Frost Fighters come with the storm or for a pack on its way, the thief has his own times. */
    private boolean visiting(int spot){
        int people=deliveries==null?0:deliveries.spots.size();if(spot>=people)return grinch.here(spot-people);
        var drop=deliveries.receiver(spot);if(drop==null||storm!=null&&storm.active())return true;
        for(var run:runs.values())if(run.offer.drop()==drop)return true;return false;
    }
    private boolean deliveryPage(Session s,String menu,int slot){
        if(deliveries==null||slot!=DialogPackets.SLOT_TRADE)return false;
        switch(menu){
            case "courier"->showPage(s,true,"courierTerms",deliveries.say("terms"),new Page().add(DialogPackets.SLOT_TRADE,deliveries.say("termsYes"),DialogPackets.Decoration.special("contract_supplier")).leave(deliveries.say("termsNo")));
            case "courierTerms"->{endDialog(s,true);showDeliveries(s);}
            case "frost"->{endDialog(s,true);deliver(s);}
            default->{return false;}
        }
        return true;
    }
    private void receiverPage(Session s,boolean again){
        var run=runs.get(character(s));var here=deliveries.receiver(s.pos[0],s.pos[2]);
        if(run==null||run.busy||run.offer.drop()!=here){showPage(s,again,"frostOther",Dialogues.narrated("Он ждёт посылку, но не от вас."),new Page().leave(deliveries.say("meetNo")));return;}
        showPage(s,again,"frost",deliveries.say("meet"),new Page().add(DialogPackets.SLOT_TRADE,deliveries.say("meetYes"),DialogPackets.Decoration.special("contract_supplier")).leave(deliveries.say("meetNo")));
    }
    private void showDeliveries(Session s){
        String base=deliveries.base(s.pos[0],s.pos[2]);if(base==null){enqueue(s,0,GamePackets.chat("Подойдите ближе к курьеру."));return;}
        UUID ch=character(s);var run=runs.get(ch);
        var closed=run!=null?ContractPackets.Text.key("contract.delivery.error.already_delivering"):storm==null||!storm.active()?ContractPackets.Text.of("Посылки отдают только во время снежной бури."):null;
        enqueue(s,0,Wire.dynamic(ContractPackets.LIST,deliveries.window(base,ch,reputation.base(base)==null?0:reputation.level(ch,base)-1,run,closed,System.currentTimeMillis())));
    }
    /** Contract window of the courier; false = the packet belongs to a notice board. */
    private boolean deliveryAnswer(Session s,int id,byte[] body)throws IOException{
        if(deliveries==null)return false;UUID ch=character(s);
        if(id==ContractPackets.DROP){var run=runs.get(ch);if(run!=null&&!run.busy)losePack(ch,s,run);return true;}
        if(id==ContractPackets.REQUEST){if(!ContractPackets.requestedBoard(body).startsWith(Deliveries.BOARD))return false;if(deliveries.base(s.pos[0],s.pos[2])!=null)showDeliveries(s);return true;}
        UUID slot=id==ContractPackets.ACCEPT?ContractPackets.accept(body,false).slot():ContractPackets.reject(body);
        String base=deliveries.base(s.pos[0],s.pos[2]);var offer=base==null?null:deliveries.offer(base,slot,System.currentTimeMillis());if(offer==null)return false;
        if(id==ContractPackets.ACCEPT)takePack(s,offer);
        else{var run=runs.get(ch);if(run!=null&&!run.busy&&run.offer.id().equals(slot))losePack(ch,s,run);}
        return true;
    }
    private void takePack(Session s,Deliveries.Offer offer){
        UUID ch=character(s);
        java.util.function.Supplier<String> refused=()->sessions.get(s.address)!=s||s.hp<=0||s.respawning||!offer.base().equals(deliveries.base(s.pos[0],s.pos[2]))?"no_spot":runs.containsKey(ch)||strayPacks.containsKey(ch)?"already_delivering"
            :storm==null||!storm.active()?"storm":deliveries.used(ch,offer,System.currentTimeMillis())?"used":economy.balance(ch)<offer.deposit()?"not_enough_money":null;
        String why=refused.get();if(why!=null){packRefused(s,why);return;}
        var worn=new ItemStack[1];
        inventories.trade(ch,(mine,items)->{
            worn[0]=mine.at(Deliveries.BACK);
            return mine.replace(Deliveries.load(mine,inventories.makeStacks(items,Map.of(offer.pack(),1),1).get(0)),0);
        },market,()->{
            String late=refused.get();if(late!=null)throw new IllegalArgumentException(late);
            if(!economy.spend(ch,offer.deposit()))throw new IllegalArgumentException("not_enough_money");
        },plan->{
            var run=new Deliveries.Run(offer,System.currentTimeMillis()+offer.seconds()*1000L,worn[0]);runs.put(ch,run);deliveries.use(ch,offer,System.currentTimeMillis());deliveries.accepted++;
            inventoryChanged(s,plan,()->{});if(sessions.get(s.address)==s){showRun(s,run);showDeliveries(s);}
        },error->{packRefused(s,error);if(sessions.get(s.address)==s&&deliveries.base(s.pos[0],s.pos[2])!=null)showDeliveries(s);});
    }
    private void packRefused(Session s,String why){
        if(sessions.get(s.address)!=s)return;
        enqueue(s,0,GamePackets.chat(switch(why){
            case "not_enough_money"->"Недостаточно средств для залога.";
            case "already_delivering"->"Вы уже доставляете другую посылку.";
            case "storm"->"Посылки отдают только во время снежной бури.";
            case "used"->"Эту посылку сегодня уже брали.";
            case "inventory_full","no_space"->"В инвентаре нет места для вашего рюкзака.";
            default->"Не получилось взять посылку ("+why+").";}));
    }
    private void showRun(Session s,Deliveries.Run run){
        run.shown=-1;enqueue(s,0,Wire.dynamic(ContractPackets.ACTIVE,ContractPackets.active(Deliveries.place(run.offer.drop()),ContractPackets.Text.key("contract.delivery.status.delivery"),Deliveries.card(run.offer))));
    }
    private void advanceDeliveries(long now){
        if(grinch!=null)grinch.tick(now);
        if(deliveries==null||now<deliveriesAt)return;deliveriesAt=now+250;
        for(var e:List.copyOf(runs.entrySet())){
            UUID ch=e.getKey();var run=e.getValue();Session s=online(ch);if(run.busy)continue;
            if(s==null){run.shown=-1;run.told=null;if(now>=run.until)losePack(ch,null,run);continue;}
            if(s.teleport!=null)continue;
            if(now>=run.until||s.hp<=0||s.respawning||!Deliveries.pack(inventory(s).at(Deliveries.BACK))){losePack(ch,s,run);continue;}
            if(run.told!=s){run.told=s;showRun(s,run);}
            int left=(int)((run.until-now+999)/1000);if(left!=run.shown){run.shown=left;enqueue(s,0,Wire.dynamic(ContractPackets.TICKS,ContractPackets.ticksToExplode(left*20)));}
        }
        for(Session s:readySessions()){UUID ch=character(s);if(!runs.containsKey(ch)&&!strayPacks.containsKey(ch))for(var item:inventory(s).items().values())if(Deliveries.pack(item)){strayPacks.put(ch,null);break;}}
        for(var ch:List.copyOf(strayPacks.keySet())){
            Session s=online(ch);if(s==null||inventories.busy(ch))continue;var worn=strayPacks.get(ch);
            inventories.edit(ch,(mine,items)->Deliveries.unload(mine,worn),plan->{strayPacks.remove(ch);if(sessions.get(s.address)==s)inventoryChanged(s,plan,()->{});},why->{if("nothing_to_do".equals(why))strayPacks.remove(ch);});
        }
    }
    /** Time over, thrown away, taken off or dead: the pack blows up where the player is. */
    private void losePack(UUID ch,Session s,Deliveries.Run run){
        runs.remove(ch);deliveries.exploded++;strayPacks.put(ch,run.back);if(s==null)return;
        enqueue(s,0,Wire.dynamic(ContractPackets.ACTIVE,ContractPackets.noActive()));
        enqueue(s,0,NativeSocialPackets.notification(new Notices.Notice("Посылка взорвалась","Залог не возвращается.","snowflake",null,0),System.currentTimeMillis()));
        var blast=inventories.mineBlast(run.offer.pack());if(blast!=null)explode(UUID.randomUUID(),new World.Vec(s.pos[0],s.pos[1]+.6,s.pos[2]),blast,null,null);
    }
    private void deliver(Session s){
        UUID ch=character(s);var run=runs.get(ch);if(run==null||run.busy||run.offer.drop()!=deliveries.receiver(s.pos[0],s.pos[2]))return;
        var offer=run.offer;run.busy=true;var reward=new ArrayList<ItemStack>();var letter=new PostOffice.Letter[1];
        inventories.trade(ch,(mine,items)->{
            reward.addAll(inventories.makeStacks(items,Map.of(offer.crate(),1),MailPackets.GRID_SLOTS));
            return mine.replace(Deliveries.unload(mine,run.back),0);
        },market,()->{
            if(sessions.get(s.address)!=s||runs.get(ch)!=run||s.hp<=0)throw new IllegalArgumentException("delivery_changed");
            letter[0]=post.send(null,"",ch,s.grant.name(),MailPackets.DAILY_REWARDS,"Награда за доставку","Ваша награда за доставку товара. Возвращенный залог: "+offer.deposit()+" руб.",offer.money()+offer.deposit(),reward,System.currentTimeMillis());
        },plan->{
            runs.remove(ch);deliveries.delivered++;delivered(letter[0]);
            var gain=reputation.add(ch,offer.base(),offer.points());inventoryChanged(s,plan,()->{});if(sessions.get(s.address)!=s)return;
            reputationGain(s,gain);enqueue(s,0,Wire.dynamic(ContractPackets.ACTIVE,ContractPackets.noActive()));
            enqueue(s,0,NativeSocialPackets.notification(new Notices.Notice("Посылка доставлена","Награда пришла почтой, забрать её можно у курьера на базе.","gift",null,0),System.currentTimeMillis()));
        },error->{run.busy=false;enqueueOrRetire(s,GamePackets.chat("Посылку не приняли ("+error+"). Попробуйте ещё раз."));});
    }

    // warmth in a snowstorm
    /** A placed burner. */
    private static final class PlacedFire{final World.Vec at;final double range;final long until;long retryAt;boolean removing;PlacedFire(World.Vec at,double range,long until){this.at=at;this.range=range;this.until=until;}}
    private final Map<UUID,PlacedFire> placedFires=new HashMap<>();private szserver.world.LootMapIndex mapIndex;
    /** Reach of the campfires of the map and of a pack on somebody's back. */
    private static final double WARM=5,WARMTH=25;
    private boolean warm(Session s){
        for(var fire:placedFires.values())if(!fire.removing&&distance(s.pos,new double[]{fire.at.x(),fire.at.y(),fire.at.z()})<=fire.range)return true;
        for(var ch:runs.keySet()){Session carrier=online(ch);if(carrier!=null&&carrier.pos!=null&&distance(s.pos,carrier.pos)<=WARM)return true;}
        if(stormEvents!=null&&stormEvents.warm(s.pos[0],s.pos[1],s.pos[2]))return true;
        return mapIndex!=null&&!mapIndex.near(szserver.world.LootMapIndex.FIRE,s.pos[0],s.pos[1],s.pos[2],WARM).isEmpty();
    }
    private void advanceFires(long now){
        for(var e:List.copyOf(placedFires.entrySet())){
            var id=e.getKey();var fire=e.getValue();if(fire.removing||now<fire.until||now<fire.retryAt)continue;fire.removing=true;
            sceneAccess.damage((int)Math.floor(fire.at.x()/16),(int)Math.floor(fire.at.z()/16),id,SceneDamage.Kind.TRIGGER,1).whenComplete((ok,error)->barricadeCompleted.add(()->{
                Throwable cause=error;while(cause!=null&&cause.getCause()!=null)cause=cause.getCause();
                if(cause==null||"mine_already_removed".equals(cause.getMessage()))placedFires.remove(id);else{fire.removing=false;fire.retryAt=System.nanoTime()+1_000_000_000L;}
            }));
        }
    }

    private Reputation reputation;private Friends friends;
    /** The game's own bar in the middle of the screen, with the new level when there is one. */
    private void reputationGain(Session s,Reputation.Gain g){
        if(g==null||sessions.get(s.address)!=s)return;var b=g.base();int before=g.before(),after=g.after(),end=after==b.max()?g.levelUp()?-1:Math.max(g.total(),b.levels()[after-1]+1):b.levels()[after];
        enqueue(s,0,ZoneBannerPackets.progress(CrucialWire.Text.key(b.titleKey()),g.points(),g.total()-g.points(),CrucialWire.Text.key(Reputation.levelKey(b,before)),b.levels()[before-1],
            CrucialWire.Text.key(Reputation.levelKey(b,after)),b.levels()[after-1],g.levelUp(),end));
    }
    private byte[] reputationBanner(Session s,String base){
        var b=reputation.base(base);if(b==null)return null;int points=reputation.points(character(s),base),level=Reputation.levelAt(b,points);
        return ZoneBannerPackets.settlement(CrucialWire.Text.key(b.titleKey()),CrucialWire.Text.key(Reputation.levelKey(b,level)),b.alliance()==null?"all":b.alliance(),b.levels()[level-1],points,level==b.max()?-1:b.levels()[level]);
    }
    private List<String> barterLocks(Session s,Traders.Barter b){return b.access()==null?List.of():b.access().missing(reputation.levels(character(s)),s.faction);}
    private boolean barterLocked(Session s,Traders.Barter b){
        if(barterLocks(s,b).isEmpty())return false;var t=traders.treeTrader(b.trader());
        enqueue(s,0,GamePackets.chat("Недостаточно репутации"+(t==null?"":" на базе «"+Reputation.name(t.settlement())+"»")+". Ваша репутация: /rep"));return true;
    }
    private static String contractKey(UUID ch,Contracts.Def d){return ch+"|"+d.id();}
    private final Map<String,String> denLocations=new HashMap<>();
    /** Keeps a den active for contracts that need one and marks it for the player. */
    private void contractDens(){
        if(contracts==null||worldLoot==null)return;var need=new HashMap<String,java.util.function.Predicate<WorldCamps.Den>>();
        for(Session s:readySessions()){UUID ch=character(s);
            for(var a:contracts.active(ch)){var d=contracts.def(a.id);if(d==null||!d.board()||!(d.kind().equals("den")||d.kind().equals("kill")&&!d.posting().area().isEmpty())||a.progress>=d.count())continue;
                need.put(contractKey(ch,d),den->den.kind()!=WorldCamps.Kind.STALKER&&den.kind()!=WorldCamps.Kind.FIGHTER&&(d.target().equals("mutant")?den.kind()==WorldCamps.Kind.MUTANT:d.target().equals(den.kind()==WorldCamps.Kind.ZOMBIE?"zombie":den.species()))
                    &&d.here(denLocations.computeIfAbsent(den.id(),k->Objects.toString(worldLoot.locationName(den.at().x(),den.at().z()),""))));}}
        if(quests!=null)for(Session s:readySessions()){UUID ch=character(s);for(var a:quests.active(ch)){var step=quests.step(a);if(step==null||!step.kind().equals("kill")||step.target().equals("stalker")||a.progress>=step.count())continue;
            need.put(questKey(ch,a.id),den->den.kind()!=WorldCamps.Kind.STALKER&&den.kind()!=WorldCamps.Kind.FIGHTER&&step.hits(den.kind()==WorldCamps.Kind.ZOMBIE?"zombie":den.species(),den.kind()==WorldCamps.Kind.ZOMBIE?"zombie":"mutant")
                &&(step.location().isEmpty()||places(den.at().x(),den.at().z()).stream().anyMatch(step.location()::equalsIgnoreCase)));}}
        living.wanted(need);
    }
    /** Moves the marker when a den is cleared or replaced. */
    private void advanceContracts(){
        if(contracts==null||tick%40!=0)return;advanceQuests();contractDens();
        for(Session s:readySessions()){UUID ch=character(s);var spots=new HashMap<String,World.Vec>();for(var a:contracts.active(ch)){var d=contracts.def(a.id);var at=d==null?null:living.wantedAt(contractKey(ch,d));if(at!=null)spots.put(a.id,at);}
            if(quests!=null)for(var a:quests.active(ch)){var at=living.wantedAt(questKey(ch,a.id));if(at!=null)spots.put("quest:"+a.id,at);}
            if(!spots.equals(s.contractSpots)){s.contractSpots=spots;syncQuests(s,true);}}
    }
    private void payContract(Session s,UUID ch,Contracts.Def d){
        long bal=economy.balance(ch);
        enqueue(s,0,NativeSocialPackets.currencyEarned("money",d.reward()));
        enqueue(s,0,Wire.dynamic(QuestPackets.TOAST_CLASS,QuestPackets.questToast("quest_finished",d.title(),QuestPackets.COMMON,Contracts.questId(d.id()),System.currentTimeMillis())));
        if(s.trackedQuest==Contracts.questId(d.id()))s.trackedQuest=-1;syncQuests(s,true);
        enqueue(s,0,GamePackets.chat("Заказ «"+d.title()+"» выполнен: +"+d.reward()+" ₽. Баланс: "+bal+" ₽"));
    }
    private void handInContracts(Session s,String trader){
        UUID ch=character(s);
        if (!market.available()) {enqueue(s,0,GamePackets.chat("Дождитесь сохранения сделки."));return;}
        var ready = new ArrayList<Contracts.Def>();
        for (var a : contracts.readyKills(ch,trader)) {
            var d = contracts.def(a.id);
            if(d!=null) ready.add(d);
        }
        var batch = fetchPlan(ch,trader);
        ready.addAll(batch.orders());
        if (ready.isEmpty()) {enqueue(s,0,GamePackets.chat("Нечего сдавать этому торговцу."));return;}
        var active = contracts.active(ch);
        Runnable finish = () -> {
            var current = contracts.active(ch);
            long total = 0;
            for (var d : ready) {
                if (contracts.def(d.id())!=d || !TradePlans.unchanged(active,current,d))
                    throw new IllegalArgumentException("contract_changed");
                total = Math.addExact(total,d.reward());
            }
            Math.addExact(economy.balance(ch),total);
            for (var d : ready) contracts.finish(ch,d.id());
            economy.earn(ch,total);
        };
        Runnable paid = () -> {
            if (sessions.get(s.address)==s) for (var d : ready) payContract(s,ch,d);
        };
        if (batch.required().isEmpty()) {finish.run();market.confirm(paid);return;}
        inventories.trade(ch,(inv,items)->TradePlans.remove(inv,batch.required(),item->true),market,finish,
            plan->{market.confirm(paid);inventoryChanged(s,plan,()->{});},
            error->enqueue(s,0,GamePackets.chat("Не удалось сдать заказы: "+error)));
    }
    /** Advances kill contracts. */
    private void contractKill(Session s,World.View victim){
        if(contracts==null)return;var mob=szserver.client.MobVisuals.species(victim.id());String kind=killKind(victim.id()),species=mob==null?null:mob.key();UUID ch=character(s);
        contractProgress(s,contracts.onKill(ch,species,kind,worldLoot==null?null:worldLoot.locationName(victim.x(),victim.z())));
    }
    private void contractProgress(Session s,List<Contracts.Progress> steps){
        for(var p:steps){
            if(p.completed()&&p.def().board()){boardReward(s,p.def());continue;}
            String giver=p.active().giverName.isEmpty()?"заказчику":p.active().giverName;
            contractToast(s,p.def(),p.completed()?"Выполнено! Вернись к "+giver+" за наградой.":contractObjective(p.def(),p.active().progress));
            syncQuests(s,p.completed());
        }
    }
    private void lootNotice(Session s,String title,int item,int count){
        UUID id=UUID.nameUUIDFromBytes(("loot:"+character(s)+":"+item).getBytes(java.nio.charset.StandardCharsets.UTF_8));long now=System.currentTimeMillis();
        enqueue(s,0,lootStackToast?NativeSocialPackets.itemNotice(title+" ×"+count,item,now,id):NativeSocialPackets.notification(new Notices.Notice(title+" ×"+count,economy.itemName(item),"gift",null,0),now,id));
    }
    /** What a dead creature holds for the player who killed it: one of its parts with bodyPartChance, and what the player's tasks need from it. */
    private List<LootTables.Drop> bodyLoot(Session s,World.View victim){
        String kind=killKind(victim.id());if(kind==null&&ZombieHorde.owns(victim.id()))kind="zombie";if(loot==null||!lootTables.flag("enabled")||kind==null||kind.equals("stalker"))return List.of();
        var mob=szserver.client.MobVisuals.species(victim.id());String species=mob==null?null:mob.key();var random=new Random();var items=new ArrayList<Integer>();
        boolean searchable=random.nextDouble()<lootTables.number("bodyPartChance");
        List<LootTables.Drop> gifts=searchable&&newYear!=null?newYear.roll(victim.x(),victim.z(),mob!=null?NyRewards.Source.MUTANT:NyRewards.Source.PEOPLE,random):List.of();
        if(kind.equals("fighter")){if(!searchable)return List.of();var found=new ArrayList<>(lootTables.pockets(victim.x(),victim.z(),random));found.addAll(gifts);return found;}
        if(worldLoot!=null&&searchable)items.add(worldLoot.part(victim.x(),victim.z(),species,random));
        if(contracts!=null)for(String token:contracts.carried(character(s),species,kind,random))items.add(economy.resolveItem(token));
        var found=new ArrayList<>(items.stream().filter(Objects::nonNull).map(item->new LootTables.Drop(item,1,0,null)).toList());found.addAll(gifts);return found;
    }
    // barter: links in 899 -> C2S 1125 -> S2C 1936 (window 42) -> token request -> C2S 1640
    static final int BARTER_OPEN_ID=1125,BARTER_EXCHANGE_ID=1640,BARTER_AFTER_ID=314,BARTER_RECIPE_ID=312,BARTER_BACK_ID=947;
    private int bartersOpened,bartersDone,barterFailures;private String barterError="";
    private void barterOpen(Session s,int barterId,int variant){
        var b=traders.barter(barterId);
        if(b==null||!barterAllowed(s,b)){barterFailures++;barterError="open "+barterId;enqueue(s,0,GamePackets.chat("Подойдите к торговцу."));return;}
        if(barterLocked(s,b))return;barterShow(s,b,variant);
    }
    private void barterShow(Session s,Traders.Barter b,int variant){
        if(variant<0||variant>=b.offers().size())variant=0;
        barterCartReturn(s);s.barter=b;s.barterVariant=variant;bartersOpened++;String title=null;
        for(var spot:living.traders())if(spot.trader().equals(b.trader())){title=spot.name();break;}
        enqueue(s,0,Traders.openBarter(b,variant,title,traders.extra(b,personalLimits.used(character(s),traders.limit(b)))));
        var balances=new HashMap<Integer,byte[]>();UUID ch=character(s);
        for(var o:b.offers())if(!o.currency().equals("money")){long v=economy.wallet(ch,o.currency());balances.put(Traders.BARTER_CURRENCIES.get(o.currency()),Wire.bytes(out->out.writeLong(v)));}
        if(!balances.isEmpty())enqueue(s,0,GamePackets.attributes(++tick,0,balances));
    }
    /** Allowed at the trader the player talks to, or anywhere in that trader's settlement. */
    private boolean barterAllowed(Session s,Traders.Barter b){
        var w=s.vendor;if(w!=null&&w.stock().barters().contains(b)&&vendorReachable(s))return true;
        var t=traders.treeTrader(b.trader());return t!=null&&t.visibleTo(s.faction)&&atSettlement(s,t.settlement());
    }
    private boolean atSettlement(Session s,String settlement){
        if(living==null||settlement.isEmpty())return false;
        for(var spot:living.traders()){if(Math.hypot(spot.at().x()-s.pos[0],spot.at().z()-s.pos[2])>60)continue;
            var t=traders.treeTrader(spot.trader());if(t!=null&&t.settlement().equals(settlement))return true;}
        return false;
    }
    private boolean treeEnabled;private int treesOpened,treeGo;private String treeError="";
    private List<BarterTreePackets.Settlement> treeSettlements(Session s,List<Traders.TreeTrader> shown,String talking){
        var out=new LinkedHashMap<String,BarterTreePackets.Settlement>();
        for(var t:shown){boolean here=t.id().equals(talking)||atSettlement(s,t.settlement());var old=out.get(t.settlement());
            if(old==null||here&&!old.access())out.put(t.settlement(),BarterTreePackets.Settlement.simple(t.settlement(),t.tree().equals(BarterTreePackets.ARCADES_TREE)?999:reputation.level(character(s),t.settlement())-1,here));}
        return List.copyOf(out.values());
    }
    private String talkingTo(Session s){return s.vendor!=null&&vendorReachable(s)?s.vendor.stock().id():null;}
    /** RPC 466: type 67 = barter tree, type 48 = barter items in the personal storage (always none). */
    private boolean barterRpc(Session s,byte[] body)throws IOException{
        if(body.length<6)return false;int type=(body[4]&255)<<8|body[5]&255;
        if(type==BarterTreePackets.RPC_STORAGE){enqueue(s,0,Wire.dynamic(BarterTreePackets.RPC_REPLY_CLASS,BarterTreePackets.emptyStorageReply(BarterTreePackets.readRpc(body).seq())));return true;}
        if(type!=BarterTreePackets.RPC_TREE)return false;
        var request=BarterTreePackets.readRpc(body);
        if(!treeEnabled||!traders.isTree(request.treeId())){barterBack(s);return true;}
        barterCartReturn(s);s.barter=null;vendorCartReturn(s);String talking=talkingTo(s);var shown=traders.treeFor(request.treeId(),s.faction,talking);treesOpened++;
        enqueue(s,0,Wire.dynamic(BarterTreePackets.RPC_REPLY_CLASS,BarterTreePackets.treeReply(request.seq(),treeSettlements(s,shown,talking),shown.stream().map(Traders.TreeTrader::id).toList())));
        return true;
    }
    /** false = this trader has no tree. */
    private boolean openTree(Session s,String trader){
        var t=traders.treeTrader(trader);if(!treeEnabled||t==null)return false;
        try{var shown=traders.treeFor(t.tree(),s.faction,trader);barterCartReturn(s);s.barter=null;
            byte[] packet=Wire.dynamic(BarterTreePackets.OPEN_CLASS,BarterTreePackets.openTree(t.tree(),treeSettlements(s,shown,trader),shown.stream().map(Traders.TreeTrader::id).toList(),trader));
            treesOpened++;enqueue(s,0,packet);return true;
        }catch(IOException error){treeError="open: "+error;return false;}
    }
    /** C2S 2001: the "go to" button of a tree recipe. */
    private void barterGo(Session s,BarterTreePackets.Go go){
        treeGo++;Traders.Barter b=null;try{b=traders.treeBarter(go);}catch(RuntimeException error){treeError="go: "+error.getMessage();}
        if(b==null){treeError="go "+go;enqueue(s,0,GamePackets.chat("Этот обмен пока недоступен на локальном сервере."));return;}
        if(!barterAllowed(s,b)){enqueue(s,0,GamePackets.chat("Этот обмен доступен только на базе торговца."));return;}
        if(barterLocked(s,b))return;
        int variant=0;for(int i=0;i<b.offers().size();i++)if(b.offers().get(i).index()==go.variant())variant=i;
        barterShow(s,b,variant);
    }
    /** On ESC the barter window sends RPC 67 or 947 and stays open until a reply replaces the screen. */
    private void barterBack(Session s){
        barterCartReturn(s);s.barter=null;var w=s.vendor;bartersBack++;
        if(w==null){enqueue(s,0,DialogPackets.closePacket());return;}
        vendorCartReturn(s);
        enqueue(s,0,Traders.open(w.entity(),w.stock(),b->barterLocks(s,b)));
    }
    private int bartersBack;
    private long currencyBalance(UUID ch,String currency){return currency.equals("money")?economy.balance(ch):economy.wallet(ch,currency);}
    private boolean currencySpend(UUID ch,String currency,long amount){return amount<=0||(currency.equals("money")?economy.spend(ch,amount):economy.spendCurrency(ch,currency,amount));}
    private void barterExchange(Session s,int amount){
        var b=s.barter;UUID ch=character(s);
        // The slots of the window empty with every answer: what was not traded is back in the backpack.
        var placed=s.barterCart.cells.values().stream().map(VendorCart.Ref::from).distinct().toList();
        Runnable snapshot=()->{s.barterCart.clear();enqueue(s,0,s.barterCart.resync(inventory(s),Traders.BARTER_WINDOW));};
        if(b==null||!barterAllowed(s,b)){enqueue(s,0,GamePackets.chat("Подойдите к торговцу."));snapshot.run();return;}
        if(barterLocked(s,b)){snapshot.run();return;}
        if(s.barterBusy){enqueue(s,0,GamePackets.chat("Обмен уже выполняется."));return;}
        int max=b.canChange()?b.maxBuy():1;if(amount<1||amount>max){barterFailures++;barterError="amount "+amount;snapshot.run();return;}
        var offer=b.offers().get(Math.min(s.barterVariant,b.offers().size()-1));long cost=Math.multiplyExact(offer.cost(),(long)amount);
        var need=new LinkedHashMap<Integer,Integer>();for(int[] r:offer.items())need.merge(r[0],Math.multiplyExact(r[1],amount),Math::addExact);
        for(var e:need.entrySet()){int has=inventories.countFactory(ch,e.getKey());
            if(has<e.getValue()){enqueue(s,0,GamePackets.chat("Не хватает: "+economy.itemName(e.getKey())+" "+has+"/"+e.getValue()+"."));snapshot.run();return;}}
        if(currencyBalance(ch,offer.currency())<cost){enqueue(s,0,GamePackets.chat("Не хватает: "+currencyLabel(offer.currency())+", нужно "+cost+", есть "+currencyBalance(ch,offer.currency())+"."));snapshot.run();return;}
        if (cost < 0 || need.isEmpty() && cost == 0) {barterFailures++;snapshot.run();return;}
        var limit=traders.limit(b);if(personalLimits.left(ch,limit)<amount){enqueue(s,0,GamePackets.chat("Этот обмен доступен "+limit.most()+" раз на персонажа."));snapshot.run();return;}
        int resultCount=Math.multiplyExact(b.resultCount(),amount);
        int variant=s.barterVariant;
        String seller=s.grant.name();
        s.barterBusy=true;
        inventories.trade(ch,(inv,items)->{
            var results=inventories.makeStacks(items,Map.of(b.result(),resultCount),512);
            return TradePlans.exchange(inv,need,results,i->items.dropPolicy(i).canSellToNpc(seller),placed);
        },market,()->{
            if (sessions.get(s.address)!=s || s.barter!=b || s.barterVariant!=variant
                    || !barterAllowed(s,b) || !barterLocks(s,b).isEmpty())
                throw new IllegalArgumentException("barter_unavailable");
            if (!currencySpend(ch,offer.currency(),cost)) throw new IllegalArgumentException("insufficient_money");
        },plan->{
            personalLimits.use(ch,limit,amount);
            market.confirm(()->{
                s.barterBusy=false;
                bartersDone++;
                if(sessions.get(s.address)!=s) return;
                if(limit!=null)enqueue(s,0,Traders.limitUsed(personalLimits.used(ch,limit)));
                if(cost>0)pushCurrency(s,ch,offer.currency());
                enqueue(s,0,GamePackets.chat("Обмен: получено "+economy.itemName(b.result())+" ×"+resultCount
                    +(cost>0?" за "+cost+" "+currencyLabel(offer.currency()):"")+"."));
                snapshot.run();
            });
            inventoryChanged(s,plan,()->{});
        },error->{
            s.barterBusy=false;barterFailures++;barterError=error;
            if (sessions.get(s.address)!=s) return;
            enqueue(s,0,GamePackets.chat("inventory_full".equals(error)?"В рюкзаке нет места для обмена.":"Обмен не выполнен ("+error+")."));
            snapshot.run();
        });
    }
    private void pushCurrency(Session s,UUID ch,String currency){
        if(currency.equals("money")){pushMoney(ch,economy.balance(ch));return;}Integer attr=Traders.BARTER_CURRENCIES.get(currency);if(attr==null&&newYearTree!=null)attr=newYearTree.attribute(currency);if(attr==null)return;int number=attr;
        long v=economy.wallet(ch,currency);enqueue(s,0,GamePackets.attributes(++tick,0,Map.of(number,Wire.bytes(o->o.writeLong(v)))));
    }
    // quests given by NPCs
    private NpcQuests quests;private int questsTaken,questsDone;
    private static final int SLOT_OFFERS=7;
    private static String questKey(UUID ch,String id){return ch+"|quest:"+id;}
    private Set<String> places(double x,double z){var out=new HashSet<String>();if(worldLoot!=null){String name=worldLoot.locationName(x,z),key=worldLoot.locationKey(x,z);if(name!=null)out.add(name);if(key!=null)out.add(key);}return out;}
    private void questToast(Session s,String kind,NpcQuests.Def d){enqueue(s,0,Wire.dynamic(QuestPackets.TOAST_CLASS,QuestPackets.questToast(kind,d.title(),QuestPackets.COMMON,NpcQuests.questId(d.id()),System.currentTimeMillis())));}
    private int carried(Session s,NpcQuests.Step step){Integer item=economy.resolveItem(step.item());try{return item==null?0:inventories.countFactory(character(s),item);}catch(RuntimeException unavailable){return 0;}}
    private String itemTitle(String token){Integer item=economy.resolveItem(token);return item==null?token:String.valueOf(economy.itemName(item));}
    private String questGoal(NpcQuests.Step step){
        if(!step.text().isEmpty())return step.text();
        return switch(step.kind()){case "talk"->"Поговорить: "+step.npc();case "kill"->"Убить: "+Contracts.targetName(step.target().split("\\|")[0],2);case "spots"->"Осмотреть места";case "deliver"->"Отнести "+step.npc()+": "+itemTitle(step.item());case "fetch"->"Найти: "+itemTitle(step.item());default->"Добраться до места";};
    }
    private String questReward(NpcQuests.Def d){
        var parts=new ArrayList<String>();if(d.money()>0)parts.add(d.money()+" руб.");d.items().forEach((id,n)->parts.add(itemTitle(id)+(n>1?" ×"+n:"")));return String.join(", ",parts);
    }
    /** Quest answers on the first page: running quests that lead here and new ones. */
    private void questOptions(Session s,Page page){
        if(quests==null||s.dialogNpc.isEmpty())return;UUID ch=character(s);var waiting=quests.waiting(ch,s.dialogNpc);
        if(!waiting.isEmpty()&&page.options.stream().noneMatch(o->o.slot()==SLOT_HANDIN))page.add(SLOT_HANDIN,waiting.size()==1?"Я насчёт дела «"+quests.def(waiting.get(0).id).title()+"».":"Я насчёт твоих дел.",DialogPackets.Decoration.of(DialogPackets.ICON_COMPLETE_QUEST));
        var offers=quests.offers(ch,s.dialogNpc,s.faction,System.currentTimeMillis());
        if(!offers.isEmpty())page.add(SLOT_OFFERS,offers.size()==1?offers.get(0).title():"Есть дело для меня?",DialogPackets.Decoration.of(DialogPackets.ICON_AVAILABLE_QUEST));
    }
    private boolean questPage(Session s,String menu,int slot){
        if(quests==null)return false;UUID ch=character(s);long now=System.currentTimeMillis();
        if(menu.equals("greet")&&slot==SLOT_HANDIN){var waiting=quests.waiting(ch,s.dialogNpc);if(waiting.isEmpty())return false;if(waiting.size()==1){questTalk(s,waiting.get(0));return true;}
            var page=new Page();int n=0;for(var a:waiting)if(++n<=4)page.add(n,quests.def(a.id).title(),DialogPackets.Decoration.of(DialogPackets.ICON_COMPLETE_QUEST));showPage(s,true,"errands","Ну, рассказывай.",page.add(SLOT_BACK,"Вернемся к делу.",null));return true;}
        if(menu.equals("errands")){var waiting=quests.waiting(ch,s.dialogNpc);if(slot<1||slot>waiting.size())return false;questTalk(s,waiting.get(slot-1));return true;}
        var offers=quests.offers(ch,s.dialogNpc,s.faction,now);
        if(menu.equals("greet")&&slot==SLOT_OFFERS){if(offers.isEmpty())return false;if(offers.size()==1){showOffer(s,offers.get(0));return true;}
            var page=new Page();int n=0;for(var d:offers)if(++n<=5)page.add(n,d.title(),DialogPackets.Decoration.of(DialogPackets.ICON_AVAILABLE_QUEST));showPage(s,true,"offers","Дело найдётся. Выбирай.",page.add(SLOT_BACK,"Вернемся к делу.",null));return true;}
        if(menu.equals("offers")){if(slot<1||slot>Math.min(5,offers.size()))return false;showOffer(s,offers.get(slot-1));return true;}
        if(menu.equals("offer")&&slot==1){var d=quests.def(s.dialogQuest);if(d==null||!quests.take(ch,d.id(),s.faction,now))return false;questsTaken++;endDialog(s,true);
            s.trackedQuest=NpcQuests.questId(d.id());contractDens();syncQuests(s,true);questToast(s,"new",d);return true;}
        return false;
    }
    private void showOffer(Session s,NpcQuests.Def d){
        s.dialogQuest=d.id();var goals=new StringBuilder();for(var step:d.steps())goals.append("\n- ").append(questGoal(step)).append(step.count()>1?" ("+step.count()+")":"");
        String reward=questReward(d);showPage(s,true,"offer",(d.text().isEmpty()?"":d.text()+"\n")+Dialogues.narrated("«"+d.title()+"»"+goals+(reward.isEmpty()?"":"\nНаграда: "+reward)),
            new Page().add(1,"Берусь.",DialogPackets.Decoration.of(DialogPackets.ICON_AVAILABLE_QUEST)).add(SLOT_BACK,"Не сейчас.",null).leave("Мне пора идти."));
    }
    private void questTalk(Session s,NpcQuests.Active a){
        var step=quests.step(a);var d=quests.def(a.id);if(step==null||!step.spoken())return;
        if(step.items()&&carried(s,step)<step.count()){showPage(s,true,"missing",Dialogues.narrated("Нужно принести: "+itemTitle(step.item())+" "+carried(s,step)+"/"+step.count()),new Page().add(SLOT_BACK,"Вернемся к делу.",null).leave("Скоро вернусь."));return;}
        boolean last=a.step==d.steps().size()-1;
        Runnable done=()->{questStep(s,a);if(s.dialogBot==null)return;var next=quests.step(a);String text=last?d.done().isEmpty()?"Хорошая работа. Держи, что обещал.":d.done():"Понял тебя.";
            showPage(s,true,"thanks",text+(last||next==null?"":"\n"+Dialogues.narrated("Дальше: "+questGoal(next))),new Page().add(SLOT_BACK,"Вернемся к делу.",null).leave("Мне пора идти."));if(last)thank(s);};
        if(!step.items()){done.run();return;}
        inventories.takeFactory(character(s),economy.resolveItem(step.item()),step.count(),plan->inventoryChanged(s,plan,done),error->enqueue(s,0,GamePackets.chat("Не удалось отдать предмет: "+error)));
    }
    /** Current step done: start the next one or pay the reward. */
    private void questStep(Session s,NpcQuests.Active a){
        UUID ch=character(s);var d=quests.def(a.id);int number=a.step;long now=System.currentTimeMillis();if(d==null)return;
        if(!quests.advance(ch,a.id,number,now)){
            if(a.step==number)return;var next=quests.step(a);
            if(next!=null)enqueue(s,0,NativeSocialPackets.notification(new Notices.Notice(d.title(),questGoal(next),"quest_white",null,0),now,Contracts.toastId(ch,"quest:"+a.id)));contractDens();syncQuests(s,true);return;}
        questsDone++;questToast(s,"quest_finished",d);reputationGain(s,reputation.add(ch,Reputation.questBase(d.base(),s.faction),reputation.questPoints(d.id())));if(s.trackedQuest==NpcQuests.questId(d.id()))s.trackedQuest=-1;contractDens();
        if(d.money()>0){economy.earn(ch,d.money());enqueue(s,0,NativeSocialPackets.currencyEarned("money",d.money()));}
        d.items().forEach((token,n)->{Integer item=economy.resolveItem(token);if(item==null){questError="reward "+token;return;}
            inventories.give(ch,item,n,plan->inventoryChanged(s,plan,()->lootNotice(s,"Награда",item,n)),error->inventories.create(Map.of(item,n),things->{
                delivered(post.send(null,"",ch,s.grant.name(),MailPackets.DAILY_REWARDS,"Награда","Награда за «"+d.title()+"» не поместилась в рюкзак.",0,things,System.currentTimeMillis()));},lost->questError="reward "+token+": "+lost));});
        syncQuests(s,true);
    }
    private void questKill(Session s,World.View victim){
        if(quests==null)return;var mob=szserver.client.MobVisuals.species(victim.id());UUID ch=character(s);
        String kind=killKind(victim.id());if(kind==null&&ZombieHorde.owns(victim.id()))kind="zombie";if(kind==null)return;
        for(var a:quests.kill(ch,mob==null?"":mob.key(),kind,places(victim.x(),victim.z())))questProgress(s,a);
    }
    private void questProgress(Session s,NpcQuests.Active a){
        var step=quests.step(a);if(a.progress>=step.count()){questStep(s,a);return;}
        enqueue(s,0,NativeSocialPackets.notification(new Notices.Notice(quests.def(a.id).title(),questGoal(step)+": "+a.progress+"/"+step.count(),"quest_white",null,0),System.currentTimeMillis(),Contracts.toastId(character(s),"quest:"+a.id)));syncQuests(s,true);
    }
    /** Every two seconds: checks reached places and found items. */
    private void advanceQuests(){
        if(quests==null)return;quests.tick();
        for(Session s:readySessions()){if(s.teleport!=null||s.hp<=0)continue;UUID ch=character(s);
            for(var a:quests.gathered(ch,s.pos[0],s.pos[1],s.pos[2]))questProgress(s,a);
            for(var a:quests.reached(ch,s.pos[0],s.pos[1],s.pos[2]))questStep(s,a);
            for(var a:quests.active(ch)){var step=quests.step(a);if(step!=null&&step.kind().equals("fetch")&&carried(s,step)>=step.count())questStep(s,a);}}
    }
    private void npcQuestViews(Session s,List<QuestView> out){
        if(quests==null)return;UUID ch=character(s);
        for(var a:quests.active(ch)){var d=quests.def(a.id);var step=quests.step(a);if(step==null)continue;int qid=NpcQuests.questId(d.id());var goals=new ArrayList<QuestPackets.Goal>();
            if(step.items())goals.add(QuestPackets.Goal.items(itemTitle(step.item()),Math.min(carried(s,step),step.count()),step.count()));
            if(!step.kind().equals("fetch")||!step.text().isEmpty())goals.add(QuestPackets.Goal.line(questGoal(step)+(step.kind().equals("kill")||step.kind().equals("spots")?": "+a.progress+"/"+step.count():"")));
            World.Vec at=null;if(step.spoken()){double best=1e18;for(var t:living.traders())if(t.name().equalsIgnoreCase(step.npc())){double away=Math.hypot(t.at().x()-s.pos[0],t.at().z()-s.pos[2]);if(away<best){best=away;at=t.at();}}}
            else if(step.kind().equals("kill"))at=living.wantedAt(questKey(ch,a.id));else if(step.kind().equals("spots")){var open=quests.open(a,s.pos[0],s.pos[2]);if(!open.isEmpty())at=new World.Vec(open.get(0).x(),open.get(0).y(),open.get(0).z());}
            else if(step.at()!=null)at=new World.Vec(step.at().x(),step.at().y(),step.at().z());
            var spot=at;boolean last=a.step==d.steps().size()-1;String label=step.spoken()?step.npc():step.kind().equals("kill")?step.target().equals("zombie")?"Лагерь зомби":"Логово":questGoal(step);
            float radius=step.kind().equals("kill")?30f:step.kind().equals("visit")?(float)step.radius():0f;
            out.add(new QuestView(new QuestPackets.Status(qid,d.title(),QuestPackets.COMMON,QuestPackets.ALL_GOALS,goals,null,0,0),at==null?null:tracked->new QuestPackets.Marker(qid,QuestPackets.COMMON,d.title(),label,(float)spot.x(),(float)spot.y()+1.8f,(float)spot.z(),radius,false,tracked,last,true,qid,0,0),
                (d.text().isEmpty()?"":d.text()+"\n\n")+"Дал: "+d.giver()+". Шаг "+(a.step+1)+" из "+d.steps().size()+".",questReward(d),d.base().isEmpty()?"Задания":d.base()));}
    }
    // PDA quests: status 1491 + attribute 156, journal 1121, markers 1969 / 1146
    private boolean questsEnabled;private int questsSent,questJournals,questTracks;private String questError="";
    /** marker: null = no known place, argument = is this the tracked quest. group: journal heading. */
    private record QuestView(QuestPackets.Status status,java.util.function.Function<Boolean,QuestPackets.Marker> marker,String description,String reward,String group){}
    private List<QuestView> questViews(Session s){
        var out=new ArrayList<QuestView>();npcQuestViews(s,out);if(contracts==null)return out;UUID ch=character(s);
        for(var a:contracts.active(ch)){var d=contracts.def(a.id);if(d==null)continue;int qid=Contracts.questId(d.id());
            String giver=a.giverName.isEmpty()?"заказчику":a.giverName;boolean ready;QuestPackets.Goal goal;var board=d.board()?NoticeBoards.of(d.posting().place()):null;
            if(d.kill()){ready=a.progress>=d.count();goal=QuestPackets.Goal.line(contractObjective(d,a.progress));}
            else{Integer item=economy.resolveItem(d.target());int has=0;try{if(item!=null)has=inventories.countFactory(ch,item);}catch(RuntimeException ignored){}
                ready=has>=d.count();goal=QuestPackets.Goal.items(item==null?d.target():String.valueOf(economy.itemName(item)),Math.min(has,d.count()),d.count());}
            var goals=new ArrayList<QuestPackets.Goal>();goals.add(goal);if(board==null)goals.add(QuestPackets.Goal.line((ready?"Вернуться к ":"Сдать: ")+giver+" — "+d.reward()+" руб."));else if(!d.kill())goals.add(QuestPackets.Goal.line("Сдать на доске объявлений"));
            var status=new QuestPackets.Status(qid,d.title(),QuestPackets.COMMON,QuestPackets.ALL_GOALS,goals,null,0,0);
            World.Vec at=null;double best=Double.MAX_VALUE;if(board!=null)at=d.kill()?living.wantedAt(contractKey(ch,d)):board.at();else
            for(var t:living.traders())if(t.trader().equals(a.giver)){double score=t.name().equals(a.giverName)?0:1;if(score<best){best=score;at=t.at();}}
            boolean den=d.board()&&d.kill();var spot=at;String label=den?d.target().equals("zombie")?"Лагерь зомби":"Логово":a.giverName.isEmpty()?"Заказчик":a.giverName;
            out.add(new QuestView(status,at==null?null:tracked->new QuestPackets.Marker(qid,QuestPackets.COMMON,d.board()?d.title():(ready?"Сдать заказ: ":"Заказчик: ")+d.title(),label,(float)spot.x(),(float)spot.y()+1.8f,(float)spot.z(),den?30f:0f,false,tracked,ready,true,qid,0,0),
                (d.text().isEmpty()?"":d.text()+"\n\n")+d.name()+". "+(d.board()?"Награда придёт почтой.":"Заказчик: "+(a.giverName.isEmpty()?a.giver:a.giverName)+"."),d.reward()+" руб.","Контракты"));}
        return out;
    }
    /** The player removed the pin: track nothing until a new pin or task. */
    private static final int UNPINNED=-2;
    /** Sends all quest statuses, the tracked quest attribute and, when full, the markers. */
    private void syncQuests(Session s,boolean full){
        if(!questsEnabled||contracts==null||s.grant==null)return;
        try{var views=questViews(s);if(s.trackedQuest!=UNPINNED&&views.stream().noneMatch(v->v.status().questId()==s.trackedQuest))s.trackedQuest=views.isEmpty()?-1:views.get(0).status().questId();
            // The HUD keeps only the last status per quest kind, so the tracked one goes last.
            var order=new ArrayList<>(views);order.sort(Comparator.comparing(v->v.status().questId()==s.trackedQuest));
            for(var v:order)enqueue(s,0,Wire.dynamic(QuestPackets.STATUS_CLASS,QuestPackets.activeQuestStatus(v.status())));
            byte[] active=QuestPackets.activeQuestValue(Math.max(-1,s.trackedQuest));enqueue(s,0,GamePackets.attributes(++tick,0,Map.of(QuestPackets.ATTR_ACTIVE_QUEST,active)));
            if(s.rust)enqueue(s,0,GamePackets.attributes(tick,0,Map.of(10000+RustEntities.ACTIVE_SIDE_QUEST,active))); // HUD line of side quests
            if(full){var byQuest=new LinkedHashMap<Integer,List<QuestPackets.Marker>>();var visible=new ArrayList<Integer>();
                for(var v:views){if(v.marker()==null)continue;int qid=v.status().questId();byQuest.put(qid,List.of(v.marker().apply(qid==s.trackedQuest)));visible.add(qid);} // all on the map, only the tracked one in the world
                enqueue(s,0,Wire.dynamic(QuestPackets.WAYPOINTS_CLASS,QuestPackets.waypointsSync(byQuest)));
                enqueue(s,0,Wire.dynamic(QuestPackets.VISIBILITY_CLASS,QuestPackets.waypointsVisibility(visible)));}
        }catch(RuntimeException error){questError="sync: "+error;}
    }
    private void questTrack(Session s,int questId){questTracks++;
        int asked=questId;if(questId!=-1&&questViews(s).stream().noneMatch(v->v.status().questId()==asked))questId=-1;
        s.trackedQuest=questId==-1?UNPINNED:questId;syncQuests(s,true);}
    private void questJournal(Session s,int tab){questJournals++;if(!questsEnabled)return;
        try{var entries=new ArrayList<QuestPackets.Entry>();var groups=new LinkedHashMap<String,List<Integer>>();
            if(tab==0)for(var v:questViews(s)){groups.computeIfAbsent(v.group(),k->new ArrayList<>()).add(v.status().questId());entries.add(new QuestPackets.Entry(v.status(),v.description(),v.reward()));}
            enqueue(s,0,Wire.dynamic(QuestPackets.LOG_CLASS,QuestPackets.questLog(groups,Map.of(),entries,false)));
        }catch(RuntimeException error){questError="journal: "+error;}
    }
    /** Admin PDA buttons: complete or fail a quest. */
    private void questAdmin(Session s,boolean complete,int questId){
        UUID ch=character(s);if(contracts==null||!playerRules.entitled(ch))return;
        if(quests!=null)for(var q:quests.active(ch))if(NpcQuests.questId(q.id)==questId){if(complete)questStep(s,q);else{quests.drop(ch,q.id);if(s.trackedQuest==questId)s.trackedQuest=-1;questToast(s,"quest_failed",quests.def(q.id));syncQuests(s,true);}return;}
        var a=contracts.activeByQuest(ch,questId);if(a==null)return;var d=contracts.def(a.id);
        if(complete&&d!=null&&d.board()&&d.kill()){boardReward(s,d);return;}
        if(complete){if(!contracts.forceComplete(ch,a.id))enqueue(s,0,GamePackets.chat("Этот контракт сдаётся предметами — принеси их заказчику."));}
        else{int i=contracts.indexOf(ch,a.id);if(i>=0)contracts.abandon(ch,i);if(s.trackedQuest==questId)s.trackedQuest=-1;
            enqueue(s,0,Wire.dynamic(QuestPackets.TOAST_CLASS,QuestPackets.questToast("quest_failed",d==null?a.id:d.title(),QuestPackets.COMMON,questId,System.currentTimeMillis())));}
        syncQuests(s,true);
    }
    private boolean dialogsEnabled;private int dialogOpened,dialogTrades;private String dialogError="",lastDialog="";
    // mail and auction
    private PostOffice post;
    private final MarketSettlement market;
    private boolean nearService(Session s,Services service,double radius){for(var spot:living.traders())if(service.id.equals(spot.trader())&&Math.hypot(spot.at().x()-s.pos[0],spot.at().z()-s.pos[2])<=radius)return true;return false;}
    /** One of the game's own message boxes. */
    private void messageBox(Session s,String key){enqueue(s,0,Wire.dynamic(MailPackets.MESSAGE_BOX,MailPackets.messageBox(true,null,MailPackets.Text.key("stalker.gui.msg_dialog."+key))));}
    private void messageBox(Session s,boolean error,String text){enqueue(s,0,Wire.dynamic(MailPackets.MESSAGE_BOX,MailPackets.messageBox(error,null,MailPackets.Text.of(text))));}
    /** Notifies online receivers about new letters. */
    private void delivered(PostOffice.Letter... letters){
        if (letters.length > 0) market.confirm(() -> notifyMail(letters));
    }
    private void notifyMail(PostOffice.Letter... letters){
        for(var l:letters)for(Session s:readySessions())if(l.to.equals(character(s))){enqueue(s,0,Wire.dynamic(MailPackets.RECEIVED,new byte[0]));
            enqueue(s,0,NativeSocialPackets.notification(new Notices.Notice("Новое письмо",(l.fromName.isEmpty()?"":l.fromName+": ")+(l.topic.isEmpty()?l.text.substring(0,Math.min(60,l.text.length())):l.topic),"mail",null,0),System.currentTimeMillis()));}
    }
    /** Mail requests: unread count, list, delete. Bare or inside the backend envelope; false = other request. */
    private boolean mailRequest(Session s,byte[] body)throws IOException{
        if(body.length<6)return false;var r=MailPackets.request(body);UUID me=character(s);byte[] out;int type;
        switch(r.type()){
            case MailPackets.CB_UNREAD->{type=MailPackets.R_UNREAD;out=MailPackets.number(post.unread(me));}
            case MailPackets.CB_MESSAGES->{type=MailPackets.R_MESSAGES;out=post.page(me,MailPackets.messagesQuery(r.in()));}
            case MailPackets.CB_DELETE->{
                int removed=market.available()?post.delete(me,MailPackets.delete(r.in())):0;
                type=MailPackets.R_DELETE;
                out=MailPackets.number(removed);
                if (removed>0) {
                    var reply=Wire.dynamic(MailPackets.CB_REPLY,MailPackets.reply(r.seq(),type,out));
                    market.confirm(()->{if (sessions.get(s.address)==s) enqueue(s,0,reply);});
                    return true;
                }
            }
            default->{return false;}
        }
        enqueue(s,0,Wire.dynamic(MailPackets.CB_REPLY,MailPackets.reply(r.seq(),type,out)));return true;
    }
    /** Mail RPCs: may attachments be taken here, personal storage search. */
    private boolean postRpc(Session s,byte[] body)throws IOException{
        if(body.length<6)return false;var r=MailPackets.request(body);
        if(r.type()==MailPackets.CF_CAN_USE_POSTMAN){enqueue(s,0,Wire.dynamic(MailPackets.CF_REPLY,MailPackets.reply(r.seq(),MailPackets.R_CAN_USE_POSTMAN,MailPackets.flag(nearService(s,Services.MAIL,80)))));return true;}
        if(r.type()!=MailPackets.CF_STORAGE_SEARCH)return false;
        var wanted=new LinkedHashSet<>(MailPackets.search(r.in()).items());var places=new LinkedHashMap<Integer,List<MailPackets.Place>>();
        for(var e:inventory(s).items().entrySet())if(e.getKey().aggregate()==2&&!StorageLayout.trash(e.getKey())&&wanted.contains(e.getValue().id()))places.computeIfAbsent(e.getValue().id(),k->new ArrayList<>()).add(new MailPackets.Place(e.getKey().container(),e.getKey().slot(),e.getValue().count()));
        var found=new ArrayList<MailPackets.Found>();places.forEach((item,at)->found.add(new MailPackets.Found(item,MailPackets.Text.key("item."+economy.itemName(item)+".name"),at)));
        enqueue(s,0,Wire.dynamic(MailPackets.CF_REPLY,MailPackets.reply(r.seq(),MailPackets.R_STORAGE_SEARCH,MailPackets.searchReply(found))));return true;
    }
    private boolean postPacket(Session s,int id,byte[] body)throws IOException{
        UUID me=character(s);long now=System.currentTimeMillis();
        if (!market.available() && (id == MailPackets.SEND || id == MailPackets.TAKE ||
                id == MailPackets.PLACE_LOT || id == MailPackets.CANCEL_LOT || id == MailPackets.BID)) {
            messageBox(s,true,"Торговля временно приостановлена. Дождитесь сохранения.");
            return true;
        }
        switch(id){
            case MailPackets.MARK_READ->post.read(me,MailPackets.id(body));
            case MailPackets.TAKE->takeAttachment(s,MailPackets.id(body));
            case MailPackets.REPLY_TO->{if(nearService(s,Services.MAIL,80))openParcel(s,Services.MAIL,-1,null,MailPackets.replyTo(body));else messageBox(s,true,"Письма отправляет курьер на базе.");}
            case MailPackets.SEND->sendLetter(s,MailPackets.letter(body));
            case MailPackets.LIST_LOTS->{enqueue(s,0,Wire.dynamic(MailPackets.LOTS,post.lots(me,MailPackets.lotQuery(body,s.rust))));}
            case MailPackets.PLACE_LOT->placeLot(s,MailPackets.placeLot(body));
            case MailPackets.CANCEL_LOT->{var l=post.cancel(me,MailPackets.id(body),now);if(l==null)messageBox(s,true,"Этот лот снять нельзя.");else market.confirm(()->{notifyMail(l);messageBox(s,false,"Лот снят. Предмет ждёт в письме.");});}
            case MailPackets.BID->bidLot(s,MailPackets.bid(body),now);
            default->{return false;}
        }
        return true;
    }
    private void openParcel(Session s,Services kind,int entity,String npc,String receiver){
        serviceReturn(s);s.service=new ServiceWindow(kind,entity,npc);servicesOpened.merge(kind.id,1L,Long::sum);
        enqueue(s,0,kind==Services.MAIL?Wire.dynamic(MailPackets.OPEN_WRITE,MailPackets.openWrite(receiver,s.service.id)):Wire.dynamic(MailPackets.OPEN_LOT,MailPackets.window(s.service.id)));
    }
    private void takeAttachment(Session s,int id){
        java.util.function.IntConsumer answer=status->enqueue(s,0,Wire.dynamic(MailPackets.ATTACHMENT_STATUS,MailPackets.attachmentStatus(id,status)));
        if(!nearService(s,Services.MAIL,80)){answer.accept(MailPackets.TAKE_COURIER_NEEDED);return;}
        UUID me=character(s);
        var letter=post.available(me,id);
        if(letter==null){answer.accept(MailPackets.TAKE_ALREADY);return;}
        Runnable take=()->{
            if (sessions.get(s.address)!=s || !nearService(s,Services.MAIL,80)) throw new IllegalStateException("service_closed");
            if (post.available(me,id)!=letter) throw new IllegalStateException("already_taken");
            if (letter.money > Long.MAX_VALUE-economy.balance(me)) throw new IllegalArgumentException("wallet_limit");
            post.take(me,id);
            if(letter.money>0)economy.earn(me,letter.money);
        };
        Runnable paid=()->{
            if (sessions.get(s.address)!=s) return;
            if(letter.money>0)enqueue(s,0,NativeSocialPackets.currencyEarned("money",letter.money));
            answer.accept(MailPackets.TAKE_OK);
        };
        if (letter.money > Long.MAX_VALUE-economy.balance(me)) {answer.accept(MailPackets.TAKE_NO_SPACE);return;}
        if(letter.items.isEmpty()){take.run();market.confirm(paid);return;}
        inventories.trade(me,(inv,factory)->GameInventory.receiveAll(inv,letter.items),market,take,
            plan->{market.confirm(paid);inventoryChanged(s,plan,()->{});},
            error->{if(!String.valueOf(error).contains("full"))serviceError="attachment: "+error;answer.accept(MailPackets.TAKE_NO_SPACE);});
    }

    /** Plan an entire transfer from the original immutable stacks. A replaced slot, a personal item
     * or a full backpack rejects the operation before anything leaves the sender. */
    private void takeParcel(Session s, ServiceWindow w, java.util.function.Function<List<ItemStack>,Runnable> send) {
        var refs = List.copyOf(w.cells.values());
        if (w.busy || !market.available()) return;
        w.busy = true;
        var things = new ArrayList<ItemStack>();
        var confirm = new Runnable[1];
        Runnable change = () -> {
            if (s.service != w || sessions.get(s.address)!=s || !nearService(s,w.kind,80))
                throw new IllegalStateException("service_closed");
            confirm[0] = send.apply(List.copyOf(things));
        };
        Runnable queued = () -> {
            w.cells.clear();
            market.confirm(() -> {
                w.busy = false;
                confirm[0].run();
            });
        };
        java.util.function.Consumer<String> failed = error -> {
            w.busy = false;
            serviceSync(s);
            messageBox(s,true,switch (error) {
                case "personal_item" -> "Личный предмет нельзя передавать.";
                case "insufficient_money" -> "Недостаточно рублей.";
                case "item_changed" -> "Содержимое рюкзака изменилось. Выберите предметы заново.";
                default -> "Передача не выполнена (" + error + ").";
            });
        };
        if (refs.isEmpty()) {
            try { change.run(); queued.run(); }
            catch (RuntimeException error) { failed.accept(error.getMessage()); }
            return;
        }
        inventories.trade(character(s),(inv,factory)->{
            var all = new LinkedHashMap<Inventory.Address,ItemStack>();
            for (var ref : refs) {
                var stack = inv.at(ref.from());
                if (!ref.matches(stack) || all.containsKey(ref.from()) || stack.count()!=ref.count())
                    throw new IllegalArgumentException("item_changed");
                if (!factory.dropPolicy(stack).allowed()) throw new IllegalArgumentException("personal_item");
                things.add(stack);
                all.put(ref.from(),null);
            }
            return inv.replace(all,things.size());
        },market,change,plan->{
            queued.run();
            inventoryChanged(s,plan,()->{if(s.service==w)serviceSync(s);});
        },failed);
    }
    private void sendLetter(Session s,MailPackets.Letter l){
        var w=s.service;UUID me=character(s);if(w==null||w.kind!=Services.MAIL||w.busy)return;
        if(!nearService(s,Services.MAIL,80)){messageBox(s,true,"Письма отправляет курьер на базе.");return;}
        var to=post.person(l.receiver());if(to==null){messageBox(s,true,"Получатель «"+l.receiver()+"» не найден.");return;}
        if(l.text().isBlank()&&l.roubles()==0&&w.cells.isEmpty()){messageBox(s,true,"Письмо пустое.");return;}
        takeParcel(s,w,things->{
            if (!economy.spend(me,l.roubles())) throw new IllegalArgumentException("insufficient_money");
            var letter=post.send(me,s.grant.name(),to.getKey(),to.getValue(),MailPackets.FROM_PLAYERS,l.topic(),l.text(),l.roubles(),things,System.currentTimeMillis());
            return ()->{enqueue(s,0,Wire.dynamic(MailPackets.SENT,new byte[0]));notifyMail(letter);};
        });
    }
    private void placeLot(Session s,MailPackets.LotOffer offer){
        var w=s.service;UUID me=character(s);if(w==null||w.kind!=Services.AUCTION||w.busy)return;
        if(!nearService(s,Services.AUCTION,80)){messageBox(s,true,"Лоты принимает аукционист на базе.");return;}
        if(w.cells.size()!=1||offer.start()==0&&offer.buyout()==0||offer.buyout()>0&&offer.buyout()<offer.start()){messageBox(s,true,"Проверьте предмет и цену.");return;}
        if(post.lotsOf(me)>=PostOffice.MAX_LOTS){messageBox(s,true,"Достигнут предел: "+PostOffice.MAX_LOTS+" лотов.");return;}
        takeParcel(s,w,things->{
            var thing=things.get(0);
            post.place(me,s.grant.name(),thing,inventories.catalog().get(thing.id()).type(),offer.start(),offer.buyout(),offer.hours(),System.currentTimeMillis());
            return ()->messageBox(s,false,"Лот выставлен на "+offer.hours()+" ч.");
        });
    }
    private void bidLot(Session s,MailPackets.Bid b,long now){
        UUID me=character(s);var l=post.lot(b.lot());if(l==null||!l.uuid.equals(b.uuid())||l.ends<=now){messageBox(s,true,"Лот уже закрыт.");return;}
        if(l.owner.equals(me)){messageBox(s,true,"Нельзя ставить на свой лот.");return;}
        long price=l.buyout>0?Math.min(b.price(),l.buyout):b.price();if(price<PostOffice.minimum(l)&&price!=l.buyout||price<=0){messageBox(s,true,"Ставка слишком мала: нужно от "+PostOffice.minimum(l)+" ₽.");return;}
        if(!economy.spend(me,price)){messageBox(s,true,"Недостаточно рублей.");return;}
        var letters=post.bid(me,s.grant.name(),l,price,now).toArray(PostOffice.Letter[]::new);
        market.confirm(()->{notifyMail(letters);enqueue(s,0,Wire.dynamic(MailPackets.BID_MADE,MailPackets.bidMade(b.lot(),"")));});
    }
    private void openService(Session s,Services service,World.View npc,int entity){
        serviceReturn(s);vendorCartReturn(s);s.vendor=null;s.service=null;
        if(service==Services.REPAIR||service==Services.RESEARCH){
            flushWear(s,true);s.service=new ServiceWindow(service,entity,npc.id());servicesOpened.merge(service.id,1L,Long::sum);
            if(service==Services.RESEARCH){String base=baseScreens==null?null:baseScreens.at(npc.x(),npc.z());s.service.store=energy.at(character(s),base==null?"zone":base,System.currentTimeMillis());energy.advance(s.service.store,System.currentTimeMillis());}
            if(service==Services.REPAIR){s.service.limit=baseScreens==null?null:ItemCare.mechanicRank(baseScreens.at(npc.x(),npc.z()));enqueue(s,0,Wire.dynamic(ServicePackets.REPAIRMAN_CLASS,ServicePackets.openRepairman(ServicePackets.Repairman.limited("repairman",s.service.limit,(float)(1-reputation.repairDiscount(character(s)))),ServicePackets.REPAIR_WINDOW)));}
            else enqueue(s,0,Wire.concat(Wire.dynamic(ServicePackets.RESEARCH_CLASS,ServicePackets.openResearch(ServicePackets.Researcher.simple("researcher",(float)(1-reputation.researchDiscount(character(s)))),ServicePackets.RESEARCH_WINDOW)),
                energyState(s)));
            if(s.service.store!=null&&s.service.store.working())enqueue(s,0,s.service.split());
            return;
        }
        if(service==Services.MAIL||service==Services.AUCTION)openParcel(s,service,entity,npc.id(),"");
    }
    private ArtefactWork artefactWork;private final EnergyStores energy=new EnergyStores();private long energyAt;
    /** S2C 118: energy the player has at this researcher and the six cells. */
    private byte[] energyState(Session s){
        var store=s.service.store;long most=energy.capacity(store.base);
        return Wire.dynamic(ServicePackets.DISINTEGRATION_CLASS,ServicePackets.disintegration("researcher",(int)most,(int)store.energy,(float)energy.perSecond,store.progress(most)));
    }
    /** Items being split at an open researcher window. */
    private void advanceEnergy(long now){
        if(now-energyAt<1000)return;energyAt=now;
        for(Session s:sessions.values()){
            var w=s.service;if(w==null||w.store==null||w.busy||!s.ready||!w.store.working())continue;
            boolean pieces=energy.advance(w.store,now);enqueue(s,0,pieces?Wire.concat(w.split(),energyState(s)):energyState(s));
        }
    }
    /** An item goes into a splitting cell: it leaves the backpack for good, unlike the other cells. */
    private void splitPut(Session s,Inventory.Address from,int cell,int wanted,Runnable ack,Runnable reject){
        var w=s.service;var store=w.store;if(w.busy||store.cells[cell]!=null||!serviceReachable(s)){reject.run();return;}
        w.busy=true;var put=new ItemStack[1];int[] each=new int[1];
        inventories.trade(character(s),(now,items)->{
            var stack=now.at(from);if(stack==null)throw new IllegalArgumentException("nothing_to_do");int count=wanted<=0?stack.count():Math.min(wanted,stack.count());
            each[0]=artefactWork.energy(stack.id(),items.tags(stack),System.currentTimeMillis());if(each[0]<=0)throw new IllegalArgumentException("no_energy");
            put[0]=stack.count(count);var changes=new LinkedHashMap<Inventory.Address,ItemStack>();changes.put(from,stack.count(stack.count()-count));return now.replace(changes,count);
        },market,()->{
            if(sessions.get(s.address)!=s||s.service!=w||store.cells[cell]!=null)throw new IllegalArgumentException("service_closed");
            energy.advance(store,System.currentTimeMillis());energy.put(store,cell,put[0],each[0]);
        },plan->splitDone(s,w,plan,ack),error->{w.busy=false;if(error.equals("no_energy"))enqueue(s,0,GamePackets.chat("Из этого предмета энергию не получить."));reject.run();});
    }
    private void splitTake(Session s,int cell,Inventory.Address to,Runnable ack,Runnable reject){
        var w=s.service;var store=w.store;if(w.busy||store.cells[cell]==null){reject.run();return;}
        energy.advance(store,System.currentTimeMillis());var c=store.cells[cell];if(c==null){reject.run();return;}
        w.busy=true;var back=c.left();
        inventories.trade(character(s),(now,items)->{
            if(to==null||now.at(to)!=null)return now.give(back);
            try{return now.replace(Map.of(to,back),back.count());}catch(IllegalArgumentException covered){return now.give(back);}
        },market,()->{if(store.cells[cell]!=c||c.count!=back.count())throw new IllegalArgumentException("service_closed");energy.clear(store,cell);},
        plan->splitDone(s,w,plan,ack),error->{w.busy=false;reject.run();});
    }
    private void splitDone(Session s,ServiceWindow w,Inventory.Plan plan,Runnable ack){
        w.busy=false;if(sessions.get(s.address)!=s)return;
        inventoryChanged(s,plan,()->{if(s.service==w){serviceSync(s);enqueue(s,0,energyState(s));}ack.run();});
    }
    /** The generator of a base opens the charging window for detectors and scanners. */
    private boolean chargerUse(Session s,UUID object){
        var spot=mapIndex==null?null:mapIndex.get(object);if(spot==null||!spot.kind().equals(szserver.world.LootMapIndex.CHARGER))return false;
        if(spot.distance(s.pos[0],s.pos[1],s.pos[2])>8){enqueue(s,0,GamePackets.chat("Подойдите ближе к генератору."));return true;}
        serviceReturn(s);vendorCartReturn(s);s.vendor=null;flushWear(s,true);
        s.service=new ServiceWindow(new World.Vec(spot.x(),spot.y(),spot.z()));servicesOpened.merge("generator",1L,Long::sum);
        enqueue(s,0,Wire.dynamic(ServicePackets.CHARGER_CLASS,Wire.bytes(o->o.writeInt(ServicePackets.CHARGER_WINDOW))));return true;
    }
    private final ItemCare care;
    private final Map<String,Long> servicesOpened=new TreeMap<>();private String serviceError="";private final ArrayDeque<String> serviceTrace=new ArrayDeque<>();
    private boolean serviceReachable(Session s){
        var w=s.service;if(w==null||s.hp<=0)return false;
        if(w.generator())return Math.hypot(Math.hypot(w.at.x()-s.pos[0],w.at.z()-s.pos[2]),w.at.y()-s.pos[1])<8;
        for(World.View bot:world.snapshot().entities())if(bot.id().equals(w.npc))
            return bot.health()>0 && Math.hypot(Math.hypot(bot.x()-s.pos[0],bot.z()-s.pos[2]),bot.y()-s.pos[1])<8;
        return false;
    }
    /** Window closed: resend the backpack, the items never left it. */
    private void serviceReturn(Session s){
        var w=s.service;if(w==null||w.cells.isEmpty())return;boolean worn=w.cells.values().stream().anyMatch(r->r.from().aggregate()==0);w.cells.clear();if(s.grant!=null&&sessions.get(s.address)==s){enqueue(s,0,InventoryPackets.snapshot(inventory(s),0,1,0));if(worn)enqueue(s,0,w.equipment(inventory(s)));}
    }
    private void serviceSync(Session s){if(s.service!=null&&sessions.get(s.address)==s)enqueue(s,0,s.service.resync(inventory(s)));}
    /** Moves of owners 43 / 44: whole stacks between backpack and window cells. Every sequence is acked. */
    private void serviceMove(Session s,int id,byte[] body){
        var w=s.service;int seq=VendorCart.sequence(id,body);Runnable ack=()->enqueue(s,0,InventoryPackets.ack(w.id,seq));Runnable reject=()->{serviceSync(s);ack.run();};
        VendorCart.Move m;try{if(id!=VendorCart.MOVE&&id!=VendorCart.QUICK){reject.run();return;}m=VendorCart.parse(id,body);}catch(IOException error){serviceError="move: "+error.getMessage();reject.run();return;}
        serviceTrace.addLast(w.kind+" "+m.src()+" -> "+m.dests()+" x"+m.count());while(serviceTrace.size()>12)serviceTrace.removeFirst();
        if(m.dests().isEmpty()){ack.run();return;}if(m.dests().size()!=1||w.busy){reject.run();return;}
        Inventory.Address src=m.src(),dst=m.dests().get(0);Inventory inv=inventory(s);
        if(src.aggregate()==0&&dst.aggregate()==0){
            Inventory.Address from=VendorCart.backpack(src),to=VendorCart.backpack(dst);var stack=inv.at(from);if(stack==null||id!=VendorCart.MOVE||w.referenced(from)||w.referenced(to)){reject.run();return;}
            int count=stack.count();inventories.mutate(character(s),i->i.move(from,to,count,false),plan->inventoryChanged(s,plan,()->{if(!w.cells.isEmpty())serviceSync(s);ack.run();}),error->reject.run());return;
        }
        var worn=w.worn(src);
        if(src.aggregate()==0||worn!=null){
            Inventory.Address from=worn!=null?worn:VendorCart.backpack(src);var stack=inv.at(from);
            if(w.store!=null&&ServiceWindow.split(dst)){if(stack==null||w.referenced(from))reject.run();else splitPut(s,from,dst.container(),m.count(),ack,reject);return;}
            boolean fits=stack!=null&&w.slot(dst)&&!w.cells.containsKey(dst)&&!w.referenced(from)&&(w.parcel()||(w.generator()?care.rechargeable(stack.id()):w.kind==Services.REPAIR?care.repairable(stack.id()):ServiceWindow.modifier(dst)?artefactWork.modifier(stack.id()):care.artefact(stack.id())||ServiceWindow.charge(dst)&&care.artefactHolder(stack.id())))&&(id!=VendorCart.QUICK||m.count()<=0||m.count()==stack.count());
            if(!fits){reject.run();return;}w.cells.put(dst,new VendorCart.Ref(from,stack,stack.count()));ack.run();return;
        }
        if(w.store!=null&&ServiceWindow.split(src)){if(dst.aggregate()!=0)reject.run();else splitTake(s,src.container(),VendorCart.backpack(dst),ack,reject);return;}
        var ref=w.cells.get(src);if(ref==null){reject.run();return;}
        if(ref.from().equals(w.worn(dst))){w.cells.remove(src);ack.run();return;}
        if(dst.aggregate()!=0){if(ServiceWindow.split(dst)||ServiceWindow.modifier(dst)!=ServiceWindow.modifier(src)||!w.slot(dst)||w.cells.containsKey(dst)&&!dst.equals(src)){reject.run();return;}w.cells.remove(src);w.cells.put(dst,ref);ack.run();return;}
        Inventory.Address to=VendorCart.backpack(dst);if(to.equals(ref.from())){w.cells.remove(src);ack.run();return;}
        if(ref.from().aggregate()==0){w.cells.remove(src);reject.run();return;} // worn gear goes back to where it is worn
        var stack=inv.at(ref.from());if(stack==null||stack.id()!=ref.id()||inv.at(to)!=null){w.cells.remove(src);reject.run();return;}
        w.cells.remove(src);int count=stack.count();inventories.mutate(character(s),i->i.move(ref.from(),to,count,false),plan->inventoryChanged(s,plan,()->{if(!w.cells.isEmpty())serviceSync(s);ack.run();}),error->reject.run());
    }
    private interface ServiceWork{Map<Inventory.Address,ItemStack> apply(Inventory now,szserver.client.GameItems items,ItemCare.Bill bill)throws Exception;}
    /** One paid service: price and new items are computed together, money is taken when the change is saved. */
    private void serviceWork(Session s,String done,String nothing,ServiceWork work,java.util.function.ObjIntConsumer<ItemCare> count){serviceWork(s,false,done,nothing,work,count);}
    private void serviceWork(Session s,boolean withEnergy,String done,String nothing,ServiceWork work,java.util.function.ObjIntConsumer<ItemCare> count){
        var w=s.service;UUID ch=character(s);
        if(!serviceReachable(s)){enqueue(s,0,GamePackets.chat(w.generator()?"Подойдите к генератору.":"Подойдите к мастеру."));serviceSync(s);return;}
        if(w.busy)return;w.busy=true;var bill=new ItemCare.Bill(withEnergy?w.store.energy:economy.balance(ch),withEnergy);bill.discount=withEnergy?0:w.generator()?0:w.kind==Services.REPAIR?reputation.repairDiscount(ch):reputation.researchDiscount(ch);
        var selected=Map.copyOf(w.cells);
        inventories.trade(ch,(now,items)->{
            var changes=work.apply(now,items,bill);
            if (changes.isEmpty()) throw new IllegalArgumentException("nothing_to_do");
            return now.replace(changes,0);
        },market,()->{
            if (sessions.get(s.address)!=s || s.service!=w || !selected.equals(w.cells) || !serviceReachable(s))
                throw new IllegalArgumentException("service_closed");
            if (withEnergy ? !energy.spend(w.store,bill.price) : !economy.spend(ch,bill.price)) throw new IllegalArgumentException("not_enough_money:"+bill.price);
        },plan->{
            if(!withEnergy)care.roubles+=bill.price;count.accept(care,bill.items);w.follow(plan.changes());
            market.confirm(()->{
                w.busy=false;
                if(sessions.get(s.address)!=s)return;
                if(s.service==w){serviceSync(s);if(withEnergy)enqueue(s,0,energyState(s));}
                enqueue(s,0,GamePackets.chat(withEnergy?done+": потрачено энергии "+bill.price+", осталось "+w.store.energy:done+" ("+bill.items+") за "+bill.price+" ₽. Баланс: "+economy.balance(ch)+" ₽"));
            });
            inventoryChanged(s,plan,()->{});
        },error->{
            w.busy=false;if(sessions.get(s.address)!=s)return;serviceSync(s);
            enqueue(s,0,GamePackets.chat(error.equals("nothing_to_do")?nothing:error.equals("mechanic_limit")?"Механик за это не возьмётся: "+(w.limit==null?"":"ранг снаряжения для него слишком высок или ")+"максимальная прочность ниже 15%.":error.startsWith("not_enough_money:")?withEnergy?"Не хватает энергии: нужно "+error.substring(17)+", есть "+w.store.energy+".":"Недостаточно рублей: нужно "+error.substring(17)+" ₽, есть "+economy.balance(ch)+" ₽":"Не получилось ("+error+"), деньги не списаны."));if(!Set.of("nothing_to_do","mechanic_limit").contains(error)&&!error.startsWith("not_enough_money:"))serviceError=error;
        });
    }
    /** Buttons of the service windows; false = other packet. */
    private boolean servicePacket(Session s,int id,byte[] body)throws IOException{
        var w=s.service;
        switch(id){
            case ServicePackets.REPAIR_ID->{
                var r=ServicePackets.repair(body);if(w==null||w.kind!=Services.REPAIR)return true;w.prune(inventory(s));
                var at=r.all()?List.of(ItemCare.ARMOUR,ItemCare.PRIMARY,ItemCare.SECONDARY):w.sources(a->true);
                serviceWork(s,"Отремонтировано","Чинить нечего: снаряжение в порядке.",(now,items,bill)->care.repair(now,items,at,bill,w.limit),(c,n)->c.repaired+=n);return true;}
            case ServicePackets.RESEARCH_ITEM_ID->{
                if(w==null||w.kind!=Services.RESEARCH)return true;w.prune(inventory(s));var at=w.sources(ServiceWindow::grid);
                serviceWork(s,"Исследовано","Исследовать нечего: положите неисследованный артефакт.",(now,items,bill)->care.research(now,items,at,bill,new Random()),(c,n)->c.researched+=n);return true;}
            case ServicePackets.CHARGE_ID,ServicePackets.CHARGE_CONTAINER_ID->{
                if(w==null||w.kind!=Services.RESEARCH)return true;w.prune(inventory(s));
                boolean worn=false,roubles;if(id==ServicePackets.CHARGE_ID)roubles=ServicePackets.chargeWithRoubles(body);else{var c=ServicePackets.chargeContainer(body);roubles=c.roubles();worn=c.equipped();}
                var slot=w.sources(ServiceWindow::charge);var at=worn?wornHolder(s):slot.isEmpty()?null:slot.get(0);if(at==null){enqueue(s,0,GamePackets.chat("Заряжать нечего."));return true;}
                serviceWork(s,!roubles,"Заряжено","Заряжать нечего: заряд полный.",(now,items,bill)->care.charge(now,items,at,bill),(c,n)->c.charged+=n);return true;}
            case ServicePackets.BIND_ID->{
                var a=ServicePackets.bind(body);if(a==null)return true;
                var at=new Inventory.Address(a.aggregate(),a.component(),a.slot());
                // the researcher's window asks for the item in its own cell
                if(w!=null&&w.store!=null&&w.cells.get(at)!=null){w.prune(inventory(s));var cell=w.cells.get(at);if(cell==null)return true;at=cell.from();}
                var stack=inventory(s).at(at);
                if(stack!=null&&stack.stateful()&&s.binding.size()<16)s.binding.add(new ItemCare.Target(at,stack));return true;}
            case ServicePackets.RECHARGE_ID->{
                if(w==null||!w.generator())return true;w.prune(inventory(s));var at=w.sources(ServiceWindow::grid);
                serviceWork(s,"Заряжено","Заряжать нечего: заряд полный.",(now,items,bill)->care.recharge(now,items,at,bill),(c,n)->c.recharged+=n);return true;}
            case ServicePackets.MODIFY_ID->{convertArtefact(s);return true;}
            case ServicePackets.DISASSEMBLE_ID->{enqueue(s,0,GamePackets.chat("Эта услуга пока не работает на локальном сервере."));serviceSync(s);return true;}
            default->{return false;}
        }
    }
    /** Worn item that holds artefacts (container or backpack slot). */
    private Inventory.Address wornHolder(Session s){for(var e:inventory(s).items().entrySet())if(e.getKey().aggregate()==0&&care.artefactHolder(e.getValue().id()))return e.getKey();return null;}
    private Upgrades upgrades;
    /** Requests of the mechanic and researcher windows that wait for an answer; the answer unlocks the window. */
    private boolean serviceRpc(Session s,byte[] body)throws IOException{
        int type=ServicePackets.rpcType(body);
        if(type==ServicePackets.UPGRADE_ITEM[0]){upgradeItem(s,body);return true;}
        if(type==ServicePackets.RESTORE_ITEM[0]){restoreItem(s,body);return true;}
        if(type==ServicePackets.OVERLOAD[0]){overchargeArtefact(s,body);return true;}
        if(type==ServicePackets.RESTORE_ARTEFACT[0]){restoreCharge(s,body);return true;}
        return false;
    }
    /** The artefact in a cell of the researcher's window, or null with a message. */
    private Inventory.Address researcherItem(Session s,java.util.function.Predicate<Inventory.Address> cell){
        var w=s.service;if(w==null||w.store==null||w.busy)return null;
        if(!serviceReachable(s)){enqueue(s,0,GamePackets.chat("Подойдите к исследователю."));return null;}
        w.prune(inventory(s));var at=w.sources(cell);if(at.isEmpty()){enqueue(s,0,GamePackets.chat("Положите артефакт в ячейку."));return null;}
        return at.get(0);
    }
    private static String artefactProblem(String error){
        if(error.startsWith("not_enough_energy:"))return "Не хватает энергии: нужно "+error.substring(18)+".";
        return switch(error){
            case "not_researched"->"Артефакт сначала нужно исследовать.";case "potential_maximum"->"Выше потенциал не поднять.";
            case "low_charge"->"Максимальный заряд ниже 20%, сначала восстановите его.";case "not_charged"->"Сначала зарядите артефакт или используйте катализатор.";
            case "wrong_catalyst","wrong_component"->"Этот предмет не подходит к артефакту.";case "economy_insufficient_items"->"Не хватает предмета.";
            case "nothing_to_do"->"Здесь делать нечего.";case "service_closed"->"Подойдите к исследователю.";default->"Не получилось ("+error+").";};
    }
    private void overchargeArtefact(Session s,byte[] body)throws IOException{
        var r=ServicePackets.overload(body);var w=s.service;var at=researcherItem(s,ServiceWindow::charge);
        Runnable answer=()->enqueue(s,0,Wire.dynamic(BarterTreePackets.RPC_REPLY_CLASS,ServicePackets.emptyReply(r.seq(),ServicePackets.OVERLOAD_REPLY[0])));
        if(at==null){answer.run();serviceSync(s);return;}
        w.busy=true;var done=new ArtefactWork.Result[1];
        inventories.trade(character(s),(now,items)->now.replace((done[0]=artefactWork.overcharge(now,items,at,r.catalyst(),s.grant.name(),java.util.concurrent.ThreadLocalRandom.current())).changes(),0),
        market,()->{
            if(sessions.get(s.address)!=s||s.service!=w||!serviceReachable(s))throw new IllegalArgumentException("service_closed");
            energy.advance(w.store,System.currentTimeMillis());if(!energy.spend(w.store,done[0].energy()))throw new IllegalArgumentException("not_enough_energy:"+done[0].energy());
        },plan->{artefactWork.tried++;if(done[0].success())artefactWork.raised++;artefactDone(s,w,plan,answer);},error->artefactFailed(s,w,answer,error));
    }
    private void restoreCharge(Session s,byte[] body)throws IOException{
        var r=ServicePackets.restoreArtefact(body);var w=s.service;var at=researcherItem(s,ServiceWindow::charge);
        Runnable answer=()->enqueue(s,0,Wire.dynamic(BarterTreePackets.RPC_REPLY_CLASS,ServicePackets.emptyReply(r.seq(),ServicePackets.RESTORE_ARTEFACT_REPLY[0])));
        if(at==null){answer.run();serviceSync(s);return;}
        w.busy=true;inventories.edit(character(s),(inv,items)->artefactWork.restoreCharge(inv,items,at,artefactWork.component(inv,items,at,r.item(),r.slot(),r.amount())),
            plan->{artefactWork.restored++;artefactDone(s,w,plan,answer);},error->artefactFailed(s,w,answer,error));
    }
    private void convertArtefact(Session s){
        var w=s.service;var at=researcherItem(s,ServiceWindow::input);if(at==null){if(w!=null)serviceSync(s);return;}
        var used=w.sources(ServiceWindow::modifier);if(used.isEmpty()){enqueue(s,0,GamePackets.chat("Положите в ячейку сыворотку или эссенцию."));serviceSync(s);return;}
        w.busy=true;inventories.edit(character(s),(inv,items)->artefactWork.convert(inv,items,at,used.get(0),java.util.concurrent.ThreadLocalRandom.current()),
            plan->{artefactWork.converted++;var ref=w.cells.remove(ServiceWindow.INPUT);if(ref!=null)w.cells.put(ServiceWindow.OUTPUT,ref);artefactDone(s,w,plan,()->{});},error->artefactFailed(s,w,()->{},error));
    }
    private void artefactDone(Session s,ServiceWindow w,Inventory.Plan plan,Runnable answer){
        w.busy=false;w.follow(plan.changes());if(sessions.get(s.address)!=s)return;
        answer.run();inventoryChanged(s,plan,()->{if(s.service==w){serviceSync(s);enqueue(s,0,energyState(s));}});
    }
    private void artefactFailed(Session s,ServiceWindow w,Runnable answer,String error){
        w.busy=false;if(sessions.get(s.address)!=s)return;answer.run();serviceSync(s);enqueue(s,0,GamePackets.chat(artefactProblem(error)));
    }
    /** The item in the mechanic's cell, or null with a message. */
    private Inventory.Address mechanicItem(Session s){
        var w=s.service;if(w==null||w.kind!=Services.REPAIR||w.busy)return null;
        if(!serviceReachable(s)){enqueue(s,0,GamePackets.chat("Подойдите к мастеру."));return null;}
        w.prune(inventory(s));var at=w.sources(a->true);if(at.isEmpty()){enqueue(s,0,GamePackets.chat("Положите предмет в ячейку мастера."));return null;}
        return at.get(0);
    }
    private static String upgradeProblem(String error){
        return switch(error){
            case "not_upgradable"->"Этот предмет нельзя улучшить.";case "upgrade_maximum"->"Предмет уже улучшен до предела.";
            case "low_maximum"->"Максимальная прочность слишком низкая, сначала восстановите её.";
            case "upgrade_tool"->"Эти инструменты не подходят для такого уровня.";case "upgrade_part"->"Эти детали не подходят.";
            case "economy_insufficient_items"->"Не хватает инструментов или деталей.";case "mechanic_limit"->"Ранг предмета слишком высок для этого мастера.";
            case "nothing_to_do"->"Восстанавливать нечего.";case "service_closed"->"Подойдите к мастеру.";default->"Не получилось ("+error+").";};
    }
    private void upgradeItem(Session s,byte[] body)throws IOException{
        var r=ServicePackets.upgradeItem(body);int part=ServicePackets.secondItem(body,upgrades::part);var w=s.service;var at=mechanicItem(s);
        java.util.function.BiConsumer<Boolean,Boolean> answer=(success,cancelled)->enqueue(s,0,Wire.dynamic(BarterTreePackets.RPC_REPLY_CLASS,ServicePackets.upgradeReply(r.seq(),ServicePackets.UPGRADE_ITEM_REPLY[0],success,cancelled)));
        if(at==null){answer.accept(false,true);serviceSync(s);return;}
        w.busy=true;var done=new Upgrades.Result[1];
        inventories.edit(character(s),(inv,items)->{
            var gear=inv.at(at);if(gear!=null&&!care.accepts(w.limit,gear.id(),items.tags(gear)))throw new IllegalArgumentException("mechanic_limit");
            return (done[0]=upgrades.attempt(inv,items,at,r.item(),part,java.util.concurrent.ThreadLocalRandom.current())).changes();
        },plan->{
            w.busy=false;upgrades.tried++;if(done[0].success())upgrades.raised++;w.follow(plan.changes());if(sessions.get(s.address)!=s)return;
            answer.accept(done[0].success(),false);inventoryChanged(s,plan,()->{if(s.service==w)serviceSync(s);});
        },error->{w.busy=false;if(sessions.get(s.address)!=s)return;answer.accept(false,true);serviceSync(s);enqueue(s,0,GamePackets.chat(upgradeProblem(error)));});
    }
    private void restoreItem(Session s,byte[] body)throws IOException{
        var r=ServicePackets.restoreItem(body);var w=s.service;var at=mechanicItem(s);
        Runnable answer=()->enqueue(s,0,Wire.dynamic(BarterTreePackets.RPC_REPLY_CLASS,ServicePackets.emptyReply(r.seq(),ServicePackets.RESTORE_ITEM_REPLY[0])));
        if(at==null){answer.run();serviceSync(s);return;}
        w.busy=true;
        inventories.edit(character(s),(inv,items)->{
            var gear=inv.at(at);if(gear!=null&&!care.accepts(w.limit,gear.id(),Map.of()))throw new IllegalArgumentException("mechanic_limit");
            return upgrades.restore(inv,items,at,r.component(),r.count());
        },plan->{
            w.busy=false;upgrades.restored++;w.follow(plan.changes());if(sessions.get(s.address)!=s)return;
            answer.run();inventoryChanged(s,plan,()->{if(s.service==w)serviceSync(s);});
        },error->{w.busy=false;if(sessions.get(s.address)!=s)return;answer.run();serviceSync(s);enqueue(s,0,GamePackets.chat(upgradeProblem(error)));});
    }
    // Wear is collected here and written when the player pauses: a loaded weapon keeps prepared copies of its state.
    private void addWear(Session s,Inventory.Address at,double points){addWear(s,at,points,0);}
    private void addWear(Session s,Inventory.Address at,double points,double plate){
        if(!care.wear||!(points>0)&&!(plate>0)||administrator(s))return;var stack=inventory(s).at(at);if(stack==null||care.durability(stack.id())<=0)return;
        s.wear.merge(wearKey(s,at,stack),new ItemCare.Wear(new ItemCare.Target(at,stack),points,plate,0),ItemCare.Wear::combine);
        s.wearAt=System.nanoTime();
    }
    private Object wearKey(Session s,Inventory.Address at,ItemStack stack){
        UUID number=inventories.identity(character(s),at.container());return number.getMostSignificantBits()==0&&number.getLeastSignificantBits()==0?stack:number;
    }
    private long plateHits,platesBroken,platesChanged,artefactDischarges;
    /** Artefacts in the worn container use up their charge outside the bases, written every five minutes. */
    private void advanceArtefactCharge(long now){
        if(!care.wear||care.artefactHours<=0||now-artefactChargeAt<1_000_000_000L)return;double passed=artefactChargeAt==0?0:Math.min(5,(now-artefactChargeAt)/1e9);artefactChargeAt=now;
        for(Session s:sessions.values()){
            if(!s.ready||s.hp<=0||s.respawning||s.inBase||administrator(s))continue;var stack=inventory(s).at(ItemCare.CONTAINER);if(stack==null||!care.artefactHolder(stack.id())){s.worn=0;continue;}
            s.worn+=passed;if(s.worn<300)continue;
            s.wear.merge(wearKey(s,ItemCare.CONTAINER,stack),new ItemCare.Wear(new ItemCare.Target(ItemCare.CONTAINER,stack),0,0,s.worn/3600/care.artefactHours),ItemCare.Wear::combine);s.wearAt=System.nanoTime();s.worn=0;artefactDischarges++;
        }
    }
    private long artefactChargeAt;
    /** Reads the armour plate again whenever the worn suit is another item. */
    private void advancePlates(){
        for(Session s:sessions.values()){
            if(!s.ready)continue;var suit=inventory(s).at(ItemCare.ARMOUR);if(suit==s.plateSuit)continue;
            if(suit==null||s.plateSuit==null||suit.id()!=s.plateSuit.id())s.plate=null;
            if(suit==null||ArmourPlates.slots(inventories.catalog().get(suit.id()).properties())<1){s.plateSuit=suit;s.plate=null;continue;}
            if(inventories.plate(suit,read->{
                if(s.plateSuit!=suit)return;var waiting=s.wear.get(wearKey(s,ItemCare.ARMOUR,suit));
                s.plate=read==null||waiting==null?read:new ArmourPlates.Plate(read.armour(),read.absorb(),read.left()-waiting.plate()*read.armour());
            }))s.plateSuit=suit;
        }
    }
    /** Armour plate of a suit: put in, exchange or take out. */
    private void plateRequest(Session s,byte[] body)throws IOException{
        var r=ArmourPlates.request(body);int page=s.inventoryScreen.page();vendorCartReturn(s);barterCartReturn(s);
        var suit=InventoryPackets.normalizeAddress(r.suit(),r.owner(),page);var plate=r.plate()==null?null:InventoryPackets.normalizeAddress(r.plate(),r.owner(),page);
        if(!itemActionVisible(s,r.owner(),suit,plate)){rejectItemAction(s,r.owner(),r.sequence());return;}
        Runnable ack=()->enqueue(s,0,InventoryPackets.ack(r.owner(),r.sequence()));var waiting=new HashMap<>(s.wear);s.wear.clear();
        inventories.edit(character(s),(inv,items)->{
            var changes=new LinkedHashMap<>(care.wear(inv,items,waiting.values()));var now=changes.isEmpty()?inv:inv.replace(changes,0).after();
            changes.putAll(ArmourPlates.exchange(now,items,inventories.catalog(),suit,plate,r.slot()));return changes;
        },plan->{
            platesChanged++;if(suit.equals(ItemCare.ARMOUR)){s.plate=null;s.plateSuit=null;s.plateReady=plate==null?0:System.nanoTime()+2_000_000_000L;}inventoryChanged(s,plan,ack);
        },error->{
            waiting.forEach((key,p)->s.wear.merge(key,p,(newer,old)->old.combine(newer)));inventorySnapshot(s,r.owner());ack.run();
            if(!error.equals("inventory_busy"))enqueue(s,0,GamePackets.chat(error.equals("plate_slot")?"В этой броне нет места для бронепластины.":error.equals("plate_incompatible")?"Эта пластина сюда не подходит.":"Не получилось ("+error+")."));
        });
    }
    /** A bullet that can meet an armour plate. raw = damage without the target's protection; part = share of the volley that hit the body. */
    private record PlateShot(double raw,double part,ArmourPlates.Shot shot){}
    private PlateShot plateShot(double raw,double part,szserver.inventory.WeaponProfile gun,int factory,JsonObject round){
        return new PlateShot(raw,part,ArmourPlates.shot(round,inventories.catalog().get(factory).properties()).bonus((gun.traits().platePiercing()-1)*100,(gun.traits().plateWear()-1)*100));
    }
    /** Items the player agreed to make personal and newly worn ones; written when the inventory is idle. */
    private void flushBinding(Session s){
        if(s.binding.isEmpty()&&!s.wornChanged||!s.ready||s.hp<=0||s.respawning||inventories.busy(character(s))||s.reloadAt!=0||s.launcherReload!=null||s.physicalPending||s.unjamming!=null||s.unjammingPending||s.swing!=null)return;
        var stack=s.binding.poll();s.wornChanged=false;inventories.edit(character(s),(inv,items)->care.bind(inv,items,stack,s.grant.name()),plan->inventoryChanged(s,plan,()->{}),error->{if(error.equals("inventory_busy")||error.equals("inventory_factory_queue_full")){if(stack!=null)s.binding.addFirst(stack);s.wornChanged=true;}else if(!error.equals("nothing_to_do"))serviceError=error;});
    }
    private void flushWear(Session s,boolean now){
        if(s.wear.isEmpty())return;long time=System.nanoTime();if(!now&&s.wear.size()<32&&(time-s.wearAt<5_000_000_000L||time-s.wearWritten<20_000_000_000L))return;
        if(!s.ready||s.hp<=0||s.respawning||inventories.busy(character(s))||s.reloadAt!=0||s.launcherReload!=null||s.physicalPending||s.unjamming!=null||s.unjammingPending||s.swing!=null)return;
        var points=new HashMap<>(s.wear);s.wear.clear();s.wearWritten=time;
        inventories.edit(character(s),(inv,items)->care.wear(inv,items,points.values()),plan->{care.wearWrites++;inventoryChanged(s,plan,()->{if(s.service!=null&&!s.service.cells.isEmpty())serviceSync(s);});},error->{if(!error.equals("nothing_to_do"))points.forEach((key,p)->s.wear.merge(key,p,(newer,old)->old.combine(newer)));});
    }
    private void openTrader(Session s,World.View best,int bestEntity){openTrader(s,best,bestEntity,false);}
    private void openTrader(Session s,World.View best,int bestEntity,boolean barter){
        String trader=Traders.forSide(living.traderOf(best.id()),s.faction);var service=Services.of(trader);if(service!=null){openService(s,service,best,bestEntity);return;}
        try{
            var stock=Traders.view(traders.stock(trader),reputation.levels(character(s)),s.faction);
            if(!allowedTrader(s,stock)){enqueue(s,0,GamePackets.chat(living.name(best.id())+": торгую только с группировкой «"+Traders.allianceName(stock.alliance())+"». Ты — "+s.faction+"."));return;}
            if(stock.sold().isEmpty()&&stock.bought().isEmpty()&&(stock.barters().isEmpty()||!Traders.bartersEnabled)){enqueue(s,0,GamePackets.chat(living.name(best.id())+": товара за рубли нет."));return;}
            vendorCartReturn(s);s.vendor=new Traders.Window(bestEntity,best.id(),stock,System.nanoTime());vendorTraceCounts.clear();vendorTrace.clear();vendorTrace.add("open "+bestEntity+" "+trader);vendorOpened++;
            enqueue(s,0,moneyAttribute(economy.balance(character(s))));
            if((barter||stock.sold().isEmpty()&&stock.bought().isEmpty())&&!stock.barters().isEmpty()&&openTree(s,trader))return; // barter-only trader: open the tree at once
            enqueue(s,0,Traders.open(bestEntity,stock,b->barterLocks(s,b)));
            String kind=stock.type()==1?"скупщик — покупает у вас":stock.type()==3?"снабженец — продаёт вам":"торговец";
            enqueue(s,0,GamePackets.chat("Торговля: "+living.name(best.id())+" ("+kind+"; товаров "+stock.sold().size()+", скупает "+stock.bought().size()+"). Баланс: "+economy.balance(character(s))+" ₽"));
        }catch(RuntimeException error){vendorFailures++;vendorError=String.valueOf(error.getMessage());enqueue(s,0,GamePackets.chat("Торговец недоступен: "+error.getMessage()));}
    }
    private boolean vendorReachable(Session s){
        var w=s.vendor;
        if(w==null || sessions.get(s.address)!=s || !allowedTrader(s,w.stock())) return false;
        if(w.botId().isEmpty()) return playerRules.entitled(character(s)); // /items
        for(World.View bot:world.snapshot().entities()) if(bot.id().equals(w.botId()))
            return bot.health()>0 && Math.hypot(Math.hypot(bot.x()-s.pos[0],bot.z()-s.pos[2]),bot.y()-s.pos[1])<8
                && w.stock().id().equals(Traders.forSide(living.traderOf(bot.id()),s.faction));
        return false;
    }
    /** C2S 113: buy cart. Offer index = position in the sell list. */
    private void vendorBuy(Session s,Traders.Purchase p){
        Runnable ack=()->enqueue(s,0,Wire.concat(InventoryPackets.ack(p.window(),p.sequence()),Traders.refresh()));
        var w=s.vendor;UUID ch=character(s);
        if(w==null||!vendorReachable(s)){enqueue(s,0,GamePackets.chat("Подойдите к торговцу."));ack.run();return;}
        var order=new LinkedHashMap<Integer,Integer>();
        long total=0;
        for(int[] line:p.lines()){
            if(line[0]<0||line[0]>=w.stock().sold().size()||line[1]<=0){vendorFailures++;vendorError="offer index or count";ack.run();return;}
            var offer=w.stock().sold().get(line[0]);
            if(!offer.locks().isEmpty()){enqueue(s,0,GamePackets.chat("Недостаточно репутации для этого товара. Ваша репутация: /rep"));ack.run();return;}
            order.merge(offer.item(),Math.multiplyExact(offer.count(),line[1]),Math::addExact);
            total=Math.addExact(total,Math.multiplyExact(offer.price(),(long)line[1]));
        }
        if(order.isEmpty()){ack.run();return;}
        if(economy.balance(ch)<total){enqueue(s,0,GamePackets.chat("Недостаточно рублей: нужно "+total+" ₽, есть "+economy.balance(ch)+" ₽"));ack.run();return;}
        long charged=total;
        inventories.buy(ch,order,market,()->{
            if (s.vendor!=w || !vendorReachable(s)) throw new IllegalArgumentException("vendor_unavailable");
            if (!economy.spend(ch,charged)) throw new IllegalArgumentException("insufficient_money");
        },plan->{
            inventoryChanged(s,plan,()->{});
            market.confirm(()->{
                vendorBought++;
                enqueue(s,0,GamePackets.chat("Куплено за "+charged+" ₽. Баланс: "+economy.balance(ch)+" ₽"));
                thank(s);ack.run();
            });
        },error->{vendorFailures++;vendorError=error;enqueue(s,0,GamePackets.chat("Покупка отменена ("+error+")."));inventorySnapshot(s,0);ack.run();});
    }
    /** C2S 557: sells the cart; units leave the backpack here. */
    private void vendorSell(Session s,Traders.Ticket t){
        var refs=new ArrayList<>(s.sellCart.cells.values());s.sellCart.clear(); // the client has already cleared its cart
        Runnable restore=()->enqueue(s,0,InventoryPackets.snapshot(inventory(s),0,1,0));
        if(refs.isEmpty()){enqueue(s,0,InventoryPackets.ack(t.window(),t.sequence()));return;}
        var w=s.vendor;
        if(w==null||!vendorReachable(s)){enqueue(s,0,GamePackets.chat("Подойдите к торговцу."));restore.run();enqueue(s,0,InventoryPackets.ack(t.window(),t.sequence()));return;}
        UUID ch=character(s);
        var stock=w.stock();
        String seller=s.grant.name();
        var sale=new TradePlans.Sale[1];
        inventories.trade(ch,(inv,items)->{
            var offers=new ArrayList<>(stock.bought());offers.add(new Traders.Offer(CarriedLoot.PACK,1,1,"")); // worth half of what is inside
            sale[0]=TradePlans.sell(inv,refs,offers,item->items.dropPolicy(item).canSellToNpc(seller),(stack,base)->stack.id()==CarriedLoot.PACK?CarriedLoot.value(items,stack,stock.bought()):care.buyerPrice(items,stack,base));
            return sale[0].plan();
        },market,()->{
            if (s.vendor!=w || !vendorReachable(s)) throw new IllegalArgumentException("vendor_unavailable");
            economy.earn(ch,sale[0].payment());
        },plan->{
            inventoryChanged(s,plan,()->{});
            market.confirm(()->{
                long paid=sale[0].payment();
                vendorSold++;vendorSoldRoubles+=paid;
                restore.run();
                enqueue(s,0,Wire.concat(InventoryPackets.ack(t.window(),t.sequence()),Traders.refresh()));
                enqueue(s,0,NativeSocialPackets.currencyEarned("money",paid));thank(s);
            });
        },error->{vendorFailures++;vendorError="sell: "+error;restore.run();
            enqueue(s,0,InventoryPackets.ack(t.window(),t.sequence()));
            enqueue(s,0,GamePackets.chat(switch(error){
                case "nothing_to_sell"->"Нет полной партии товара для продажи.";
                case "personal_item"->"Нельзя продать вещь другого игрока.";
                default->"Продажа не удалась ("+error+").";
            }));});
    }
    private void vendorMove(Session s,int id,byte[] body){
        cartMove(s,id,body,s.sellCart,Traders.WINDOW,stack->s.vendor!=null&&(stack.id()==CarriedLoot.PACK&&!s.vendor.stock().bought().isEmpty()||s.vendor.stock().bought().stream().anyMatch(o->o.item()==stack.id()))?Integer.MAX_VALUE:0);
    }
    /** Backpack <-> slots of the items a barter asks for. */
    private void barterMove(Session s,int id,byte[] body){
        var b=s.barter;var offer=b.offers().get(Math.min(s.barterVariant,b.offers().size()-1));int times=b.canChange()?b.maxBuy():1;
        cartMove(s,id,body,s.barterCart,Traders.BARTER_WINDOW,stack->offer.items().stream().filter(r->r[0]==stack.id()).mapToInt(r->(int)Math.min(Integer.MAX_VALUE,(long)r[1]*times)).max().orElse(0));
    }
    /** Moves between the backpack and the cells of a window. Every sequence is acked. most: how many pieces a cell takes, 0 = none. */
    private void cartMove(Session s,int id,byte[] body,VendorCart cart,int window,java.util.function.ToIntFunction<ItemStack> most){
        int seq=VendorCart.sequence(id,body);Runnable ack=()->enqueue(s,0,InventoryPackets.ack(window,seq));
        Runnable reject=()->{enqueue(s,0,cart.resync(inventory(s),window));ack.run();};
        VendorCart.Move m;
        try{if(id!=VendorCart.MOVE&&id!=VendorCart.QUICK){reject.run();return;}m=VendorCart.parse(id,body);}
        catch(IOException error){vendorError="cart: "+error.getMessage();reject.run();return;}
        if(m.dests().size()!=1){if(m.dests().isEmpty())ack.run();else reject.run();return;}
        Inventory.Address src=m.src(),dst=m.dests().get(0);Inventory inv=inventory(s);
        if(src.aggregate()==0&&dst.aggregate()==1){
            Inventory.Address from=VendorCart.backpack(src);ItemStack stack=inv.at(from);
            if(stack==null||!cart.slot(dst)||cart.cells.containsKey(dst)){reject.run();return;}
            int free=Math.min(stack.count()-cart.referenced(from),most.applyAsInt(stack)),n=m.count()<=0?free:Math.min(m.count(),free);
            if(n<=0){reject.run();return;}
            cart.cells.put(dst,new VendorCart.Ref(from,stack,n));ack.run();return;
        }
        if(src.aggregate()==1&&dst.aggregate()==1){
            var ref=cart.cells.get(src);
            if(ref==null||!cart.slot(dst)||!dst.equals(src)&&cart.cells.containsKey(dst)){reject.run();return;}
            cart.cells.remove(src);cart.cells.put(dst,ref);ack.run();return;
        }
        if(src.aggregate()==1&&dst.aggregate()==0){
            var ref=cart.cells.remove(src);if(ref==null){reject.run();return;}
            Inventory.Address to=VendorCart.backpack(dst);if(to.equals(ref.from())){ack.run();return;}
            ItemStack stack=inv.at(ref.from());
            if(ref.matches(stack)&&stack.count()==ref.count()&&cart.referenced(ref.from())==0&&inv.at(to)==null){
                int count=stack.count();inventories.mutate(character(s),i->i.move(ref.from(),to,count,false),plan->inventoryChanged(s,plan,ack),error->reject.run());return;}
            reject.run();return; // the item returns to its backpack cell
        }
        if(src.aggregate()==0&&dst.aggregate()==0&&id==VendorCart.MOVE){ // inside the backpack
            Inventory.Address from=VendorCart.backpack(src),to=VendorCart.backpack(dst);ItemStack stack=inv.at(from);
            if(stack==null||cart.referenced(from)>0||cart.referenced(to)>0){reject.run();return;}
            int count=stack.count();inventories.mutate(character(s),i->i.move(from,to,count,false),plan->inventoryChanged(s,plan,ack),error->reject.run());return;
        }
        reject.run();
    }
    private void barterCartReturn(Session s){
        if(s.barterCart.isEmpty())return;s.barterCart.clear();
        if(s.grant!=null&&sessions.get(s.address)==s)enqueue(s,0,InventoryPackets.snapshot(inventory(s),0,1,0));
    }
    /** Cart dropped (1248, 1038 or window closed): resend the backpack, the items never left it. */
    private void vendorCartReturn(Session s){
        if(s.sellCart.isEmpty())return;s.sellCart.clear();
        if(s.grant!=null&&sessions.get(s.address)==s)enqueue(s,0,InventoryPackets.snapshot(inventory(s),0,1,0));
    }

    private void damageBot(Session attacker,World.View victim,float amount,boolean head){damageBot(attacker,victim,amount,head,null,new double[3]);}
    private void damageBot(Session attacker,World.View victim,float amount,boolean head,double[] impact,double[] impulse){
        if(!Float.isFinite(amount)||amount<=0)return;if(living.traderOf(victim.id())!=null||"stalker".equals(living.kind(victim.id())))return; // traders and friendly stalkers are invulnerable
        String side=living.fighterFaction(victim.id());if(side!=null&&attacker!=null&&!fighterEnemy(side,attacker))return; // so are friends of the shooter
        BotKey key=botKey(victim);Integer entity=botEntities.get(key);
        VehicleImpacts.Pending vehicleHit=vehicleBotImpacts==null?null:vehicleBotImpacts.get(key);
        long life=attacker==null?0:attacker.life;
        double toughness=living.toughness(victim.id());float dealt=(float)(amount/toughness);
        world.submit(owner->owner.damage(victim.id(),victim.incarnation(),dealt)).whenComplete((result,error)->{
            if(!combatCompleted.offer(()->{
                if(vehicleHit!=null&&(error!=null||result==null||!result.killed()))vehicleBotImpacts.remove(key,vehicleHit);
                if(error!=null){botDamageErrors++;return;}if(result==null){blockedHits++;return;}if(result.applied()<=0)return;botHits++;if(attacker!=null&&living!=null){living.shot(victim.id());if("zombie".equals(living.kind(victim.id()))&&(result.killed()||java.util.concurrent.ThreadLocalRandom.current().nextInt(3)==0))shout(victim,"zombie",result.killed()?"death":"hit");fighterHit(attacker,victim,result.killed());}if(result.killed()){botDeaths++;boolean rewarded=attacker!=null&&sessions.get(attacker.address)==attacker&&attacker.ready&&attacker.life==life;
                    emitBotCorpse(victim,impact,impulse,attacker,rewarded?bodyLoot(attacker,victim):List.of());
                    if(rewarded){contractKill(attacker,victim);questKill(attacker,victim);}}
                var mob=szserver.client.MobVisuals.species(victim.id());
                for(Session viewer:sessions.values())if(entity!=null&&viewer.ready&&viewer.bots.contains(key)){enqueue(viewer,0,szserver.client.NpcVisuals.vitals(tick,entity,result.remaining(),victim.maximumHealth(),victim.aiming(),victim));
                    if(mob!=null)enqueue(viewer,0,szserver.client.MobVisuals.sound(entity,mob.sounds()+(result.killed()?".death":".pain"),new double[]{victim.x(),victim.y(),victim.z()},1,1));}
                if(attacker!=null&&sessions.get(attacker.address)==attacker&&attacker.life==life)enqueueOrRetire(attacker,GamePackets.hit(head,(float)(result.applied()*toughness),result.killed(),false));
            }))combatCompletionDrops.incrementAndGet();
        });
    }
    /** The game's own mark on an enemy (red on the minimap, marker with health above him) for the last one of a den. */
    private void markLastOnes(){
        if(living==null)return;var last=living.lastOnes();if(last.isEmpty())return;
        for(var v:world.snapshot().entities()){
            if(v.health()<=0||!last.contains(v.id()))continue;var key=botKey(v);Integer entity=botEntities.get(key);if(entity==null)continue;String side=living.fighterFaction(v.id());
            byte[] mark=WorldEventPackets.enemyMark(entity,System.currentTimeMillis()+5000);
            for(Session s:sessions.values())if(s.ready&&s.hp>0&&s.bots.contains(key)&&(side==null||fighterEnemy(side,s))&&Math.hypot(s.pos[0]-v.x(),s.pos[2]-v.z())<=100){enqueue(s,0,mark);lastMarks++;}
        }
    }
    private long lastMarks;
    /** drops = what the owner can take from the body; nobody else can search it. */
    private void emitBotCorpse(World.View victim,double[] impact,double[] impulse,Session owner,List<LootTables.Drop> drops){
        BotKey key=botKey(victim);Integer entity=botEntities.get(key);if(entity==null||!emittedBotCorpses.add(key))return;
        World.View pose=livingBotPoses.getOrDefault(key,victim);float yaw=BotAnimation.heading(pose,botHeadings.getOrDefault(key,0f));
        List<Session> viewers=sessions.values().stream().filter(v->v.ready&&v.bots.contains(key)).toList();if(viewers.isEmpty())return;
        boolean search=!drops.isEmpty()&&viewers.contains(owner);
        var added=corpses.create(System.nanoTime(),viewers.stream().map(v->new Recipient(v.address,v.incarnation)).toList(),search?Math.round(lootTables.number("bodyMinutes")*60e9):CorpseLifecycle.LIFETIME_NANOS);corpseDespawn(added.evicted());
        if(search){searchable.put(added.corpse().entity(),added.corpse());var dead=szserver.client.MobVisuals.species(victim.id());loot.body(owner,added.corpse().entity(),new double[]{pose.x(),pose.y(),pose.z()},BarterTreePackets.Text.literal("Труп: "+(living.fighterFaction(victim.id())!=null?living.name(victim.id()):dead==null?"зомби":dead.name().toLowerCase(Locale.ROOT))),drops);}
        corpseDonors.put(added.corpse().entity(),new CorpseDonor(entity,false));retainedDonors.add(entity);
        double[] position={pose.x(),pose.y(),pose.z()},velocity={pose.vx(),pose.vy(),pose.vz()};VehicleImpacts.Pending collision=vehicleBotImpacts==null?null:vehicleBotImpacts.remove(key);if(collision!=null&&collision.expires()>=System.nanoTime()){velocity=collision.hit().velocity();impact=collision.hit().point();impulse=collision.hit().impulse();}var profile=NpcVisuals.profile(pose.id());
        ItemStack armor=pose.presentation().roots().containsKey(1)?ItemStack.read(com.google.gson.JsonParser.parseString(pose.presentation().roots().get(1)).getAsJsonObject()):null;
        var mob=szserver.client.MobVisuals.species(pose.id());
        if(mob!=null){ // animal corpse (type 29), no human animation component
            double[] at={pose.x(),pose.y(),pose.z()},speed={pose.vx(),pose.vy(),pose.vz()};
            for(Session viewer:viewers)enqueueOrRetire(viewer,Wire.concat(GamePackets.movement(tick,entity,at,yaw,0),GamePackets.animalCorpse(added.corpse().entity(),entity,mob.key(),szserver.client.MobVisuals.look(pose.id()),at,yaw,speed,impact,impulse,search&&viewer==owner)));
            return;
        }
        byte[] animation=PlayerAnimationPackets.component(BotAnimation.state(pose,yaw).swing(meleeSwing(pose)));
        double[] speed=velocity,hit=impact,push=impulse;String head=face(pose);
        for(Session viewer:viewers)enqueueOrRetire(viewer,Wire.concat(GamePackets.movement(tick,entity,position,yaw,0,animation),GamePackets.corpse(added.corpse().entity(),entity,pose.kind(),position,PlayerAnimationPackets.bodyHeading(animation,yaw),speed,hit,push,armor,profile==null?null:head==null?profile.skin():head,1,search&&viewer==owner)));
    }
    private final Map<Integer,CorpseLifecycle.Corpse<Recipient>> searchable=new HashMap<>();private Set<BotKey> dying=Set.of();
    /** Bodies of creatures that died without a hit of a player. One step later than seen, so that the hit is counted first. */
    private final Map<BotKey,Integer> bodyWaits=new HashMap<>();
    /** Players keep the dead in view until the body is made: without viewers there is none. */
    private boolean bodyPending(BotKey key){return !emittedBotCorpses.contains(key)&&tick-bodyWaits.computeIfAbsent(key,k->tick)<=4;}
    private void simulationCorpses(){
        var snapshot=world.snapshot();Set<BotKey> present=new HashSet<>(),dead=new HashSet<>();for(var actor:snapshot.entities()){BotKey key=botKey(actor);present.add(key);if(actor.health()<=0){dead.add(key);if(dying.contains(key))emitBotCorpse(actor,null,new double[3],null,List.of());}}dying=dead;
        livingBotPoses.keySet().retainAll(present);emittedBotCorpses.retainAll(present);bodyWaits.keySet().retainAll(present);if(vehicleBotImpacts!=null)vehicleBotImpacts.entrySet().removeIf(e->!present.contains(e.getKey())||e.getValue().expires()<System.nanoTime());
    }
    private void drainCombat(){advanceStatTuning();for(int count=0;count<64;count++){Runnable completion=barricadeCompleted.poll();if(completion==null)completion=combatCompleted.poll();if(completion==null)return;try{completion.run();}catch(RuntimeException error){botDamageErrors++;}}}
    private Map<String,Float> effectStats(Session s,CharacterEffects effects,long now){var stats=PlayerEffectStats.compose(inventories.stats(character(s)),java.util.stream.Stream.concat(effects.effective(medicines,now).stream().map(e->e.definition(medicines).stats()),java.util.stream.Stream.concat(s.pulses.active(now).stream().map(e->e.definition().stats()),s.anomalyMirrorUntil>anomalyClock?java.util.stream.Stream.of(Map.of("heal_efficiency",-65f)):java.util.stream.Stream.empty())).toList(),s.selectedAreas.stream().map(c->c.profile().stats()).toList(),sicknessRules.stats(s.sickness.states()),sicknessRules.profiles().stream().map(SicknessRules.Profile::accumulation).collect(java.util.stream.Collectors.toSet()),inventories::medicineStats);return s.reactions.add(statTuning==null?stats:statTuning.stats(character(s),inventories.identity(character(s),1),stats),now);}
    private void refreshStats(Session s){s.stats=effectStats(s,s.effects,System.currentTimeMillis());s.maxHp=HealthRules.maximum(s.stats);s.hp=Math.min(s.hp,s.maxHp);s.maxStamina=staminaRules.capacity(s.stats);s.stamina=Math.min(s.stamina,s.maxStamina);s.movementConfiguration=PlayerMovementConfiguration.project(packets.config(),s.stats,s.maxStamina);}
    private byte[] movementConfiguration(Session s){if(s.movementConfiguration==null)s.movementConfiguration=PlayerMovementConfiguration.project(packets.config(),s.stats,s.maxStamina);return PlayerMovementConfiguration.slowed(PlayerMovementConfiguration.withCharacterScale(s.movementConfiguration,s.characterScale),s.anomalySlow*(s.gameplayMode==PlayerRules.Mode.STALKER&&!s.overloadDisabled?s.overload.speed:1));}
    private void inputButtons(Session s,List<ClientPackets.Button> buttons){
        for(var button:buttons){if(button.bindings().contains(33)||button.device()==0&&button.code()==1){if(!s.aimReported)aim(s,button.pressed());}
            if(s.rust&&button.device()==1&&(button.code()==340||button.code()==344||button.code()==342||button.code()==346)){ // Shift, Alt (GLFW codes)
                boolean shift=button.code()==340||button.code()==344;if(shift)s.shiftDown=button.pressed();else s.altDown=button.pressed();
                if(button.pressed()&&s.shiftDown&&s.altDown&&menuOn(s))adminMenu.openBar(character(s),s.grant.name());
            }
            if(s.rust&&button.device()==1){ // hotkeys of the admin panel, developer mode only
                int c=button.code();if(c==340||c==341||c==342||c==292){if(button.pressed())s.held.add(c);else s.held.remove(c);}
                if(button.pressed()&&c!=340&&c!=341&&c!=342&&c!=344&&c!=346&&c!=296&&c!=AdminMenu.KEY|button.pressed()&&c==AdminMenu.KEY&&!s.held.isEmpty())if(administrator(s))adminMenu.hotkey(character(s),s.grant.name(),s.held.stream().filter(k->k!=c).map(k->k+"+").collect(java.util.stream.Collectors.joining())+c);
            }
            if(s.rust&&button.device()==1&&button.code()==296&&button.pressed()&&playerRules.entitled(character(s))) // F7 switches between DEV and GAME
                changeMode(s,ByteBuffer.allocate(4).putInt(administrator(s)?PlayerRules.Mode.STALKER.ordinal():PlayerRules.Mode.ADMIN.ordinal()).array());
            if(s.rust&&button.device()==1&&button.code()==AdminMenu.KEY&&button.pressed()&&s.held.isEmpty()&&menuOn(s)&&!adminMenu.open(character(s),s.grant.name())&&!s.menuHinted){s.menuHinted=true;enqueue(s,0,GamePackets.chat("Окно меню есть только у того, кто запустил мир кнопкой «Играть» в лаунчере. Команды в чате работают."));}
            if(!button.pressed())continue;
            if(button.bindings().contains(16)){
                selectHand(s,HandPackets.Selection.toggleHolster());
                continue;
            }
            if(s.rust)continue; // it reports its weapon itself (1719)
            for(int[] choice:new int[][]{{17,HandPackets.PRIMARY},{18,HandPackets.SECONDARY},{19,HandPackets.MELEE},{20,HandPackets.GRENADE},{21,HandPackets.BOLT}})if(button.bindings().contains(choice[0])){
                selectHand(s,new szserver.client.HandPackets.Selection(choice[1],false));break;
            }
        }
    }
    /** Handbook as item catalogue: with /catalog on, an admin gets the item of the opened page.
     * The entry id is the numeric item id as text; source 6 (going back) gives nothing. */
    private void handbookOpen(Session s,byte[] body){
        try{
            var in=Wire.input(body);String entry=in.readUTF();int source=in.readUnsignedByte()==0&&in.available()>=4?in.readInt():-1;
            if(!entry.matches("\\d{1,5}")||source==6||!playerRules.entitled(character(s)))return;
            if(!s.catalogGive){if(!s.catalogHinted){s.catalogHinted=true;enqueue(s,0,GamePackets.chat("Справочник можно использовать как меню выдачи предметов: /catalog on (выключить: /catalog off)."));}return;}
            long now=System.nanoTime();if(now<s.catalogNext||s.hp<=0)return;s.catalogNext=now+250_000_000L;
            int item=Integer.parseInt(entry);String name=economy.itemName(item);
            int count=name.startsWith("amm.")?60:name.startsWith("med.")||name.startsWith("food.")||name.startsWith("drink.")?5:name.startsWith("exp.")?3:1;
            UUID ch=character(s);catalogGiven++;
            inventories.give(ch,item,count,plan->inventoryChanged(s,plan,()->enqueue(s,0,NativeSocialPackets.itemNotice("Выдано ×"+count,item,System.currentTimeMillis(),null))),
                error->enqueue(s,0,GamePackets.chat("Не выдано: "+error)));
        }catch(IOException|RuntimeException malformed){catalogErrors++;}
    }
    private long catalogGiven,catalogErrors;
    // admin item menu (AdminMenu)
    private AdminMenu adminMenu;
    private Set<UUID> charactersOf(String login){return accounts.charactersOf(login);}
    public CompletableFuture<Object> menuEvents(long after,String login){return adminMenu.events(after,login);}
    public Object menuItems()throws IOException{return adminMenu.items();}
    /** One menu request for an online admin. Runs on the owner thread. */
    public CompletableFuture<Object> menuAsync(JsonObject request){
        var result=new CompletableFuture<Object>();
        try{String login=request.has("login")?request.get("login").getAsString():"";var mine=login.isEmpty()?null:charactersOf(login); // the owner thread must not wait for account data
            adminTask(()->{try{menu(request,mine,result);}catch(RuntimeException error){result.completeExceptionally(error);}});}catch(RuntimeException error){result.completeExceptionally(error);}
        return result;
    }
    private static int menuInt(JsonObject r,String key,int low,int high){if(!r.has(key))throw new IllegalArgumentException("menu_"+key);int v=r.get(key).getAsInt();if(v<low||v>high)throw new IllegalArgumentException("menu_"+key);return v;}
    private void menu(JsonObject r,Set<UUID> mine,CompletableFuture<Object> result){
        String name=r.has("player")?r.get("player").getAsString():"",action=r.has("action")?r.get("action").getAsString():"state";
        Session s=sessions.values().stream().filter(p->p.ready&&(name.isEmpty()||p.grant.name().equals(name))&&(mine==null||mine.contains(character(p)))).findFirst().orElseThrow(()->new IllegalArgumentException("menu_player_offline"));
        UUID ch=character(s);if(!playerRules.entitled(ch))throw new IllegalArgumentException("menu_requires_admin");
        switch(action){
            case "state"->{}
            case "give"->{
                int id=menuInt(r,"id",1,65535),count=menuInt(r,"count",0,10000);
                if(count==0)count=inventories.catalog().limit(new ItemStack(id,1,0,new byte[0])); // one full stack
                if(s.hp<=0||s.respawning)throw new IllegalArgumentException("menu_player_dead");
                boolean creative=administrator(s);
                inventories.give(ch,id,count,plan->{if(creative)menuRemember(s);else inventoryChanged(s,plan,()->{});result.complete(menuState(s));},error->result.completeExceptionally(new IllegalArgumentException(String.valueOf(error))));
                return;
            }
            case "ammo"->{ // one full stack of rounds for the weapon in hand
                if(s.weapon==null||s.weapon.profile().ammunition().isEmpty())throw new IllegalArgumentException("menu_no_weapon");
                var kinds=s.weapon.profile().ammunition();int id=kinds.contains(s.weapon.ammo())?s.weapon.ammo():kinds.get(0);boolean creative=administrator(s);
                inventories.give(ch,id,inventories.catalog().limit(new ItemStack(id,1,0,new byte[0])),plan->{if(creative)menuRemember(s);else inventoryChanged(s,plan,()->{});result.complete(menuState(s));},error->result.completeExceptionally(new IllegalArgumentException(String.valueOf(error))));
                return;
            }
            case "time"->{ // day ticks of dawn, noon, dusk, midnight; 160000 per day, tick 0 = 07:00
                long[] ticks={2000,8000,14000,20000};environment.update(new EnvironmentCommands.Request(ticks[menuInt(r,"index",0,3)],null,null,600));
            }
            case "ejectionStop"->{
                if(ejection.active()){ejection.stop();emissionAlertAt=0;publishEjection();if(emissions!=null)emissions.scheduleAfter(ejection,System.currentTimeMillis());if(storm!=null)storm.emissionEnded(System.currentTimeMillis(),nextEmission());
                    environment.update(new EnvironmentCommands.Request(null,null,EnvironmentCommands.Weather.AUTO,600));}
            }
            case "slot"->{
                int slot=menuInt(r,"slot",0,AdminMenu.SLOTS-1);menuSlot(s,slot,r.has("raw")?AdminMenu.stack(r.get("raw").getAsString(),menuInt(r,"count",1,65535)):null);menuRemember(s);
            }
            case "save"->{menuRemember(s);adminMenu.save(ch,menuInt(r,"set",0,AdminMenu.SETS-1));}
            case "command"->{ // runs a chat command as this player
                String text=r.has("text")?r.get("text").getAsString().trim():"";if(!text.startsWith("/")||text.length()>200||text.indexOf('\n')>=0)throw new IllegalArgumentException("menu_command");
                chat(s,text);result.complete(Map.of("done",true));return;
            }
            case "tools"->{ // tools that are player attributes in the Rust client
                if(!s.rust)throw new IllegalArgumentException("menu_rust_only");var out=new LinkedHashMap<Integer,byte[]>();
                if(r.has("noclip")){s.noclip=r.get("noclip").getAsBoolean();out.put(10080,new byte[]{(byte)(s.noclip?1:0)});}
                if(r.has("fly")){s.flySpeed=menuFactor(r,"fly");out.put(10068,Wire.bytes(o->o.writeFloat(s.flySpeed)));}
                if(r.has("walk")){s.walkSpeed=menuFactor(r,"walk");out.put(10069,Wire.bytes(o->o.writeFloat(s.walkSpeed)));}
                if(r.has("flags")){var names=new TreeSet<String>();for(var e:r.getAsJsonArray("flags"))if(names.size()<1000&&e.getAsString().length()<200)names.add(e.getAsString());s.shownFlags=names;out.put(10074,Wire.bytes(o->{o.writeInt(names.size());for(String n:names)o.writeUTF(n);}));}
                if(r.has("flagFilter")){s.flagFilter=menuInt(r,"flagFilter",0,2);out.put(10075,Wire.bytes(o->o.writeShort(s.flagFilter)));}
                if(r.has("locationFilter")){s.locationFilter=menuInt(r,"locationFilter",0,1);out.put(10077,Wire.bytes(o->o.writeShort(s.locationFilter)));}
                if(out.isEmpty())throw new IllegalArgumentException("menu_tools");
                enqueue(s,0,GamePackets.attributes(++tick,0,out));result.complete(menuTools(s));return;
            }
            case "packets"->{ // packet recorder
                if(!s.rust)throw new IllegalArgumentException("menu_rust_only");
                if(r.has("on"))s.rustPeer.recorder.on=r.get("on").getAsBoolean();if(r.has("clear"))s.rustPeer.recorder.clear();result.complete(s.rustPeer.recorder.view());return;
            }
            case "config"->{ // text of a game config file, or the names in a folder
                String path=r.get("path").getAsString();if(!path.matches("assets(/[A-Za-z0-9_./ -]{1,200})?")||path.contains(".."))throw new IllegalArgumentException("menu_config");Path root=economyConfigs;String ending=r.has("list")?r.get("list").getAsString():null;
                CompletableFuture.supplyAsync(()->{try{
                    if(ending==null)return Map.<String,Object>of("path",path,"text",szserver.util.GameResources.readString(root.resolve(path)));
                    try(var files=szserver.util.GameResources.walk(root.resolve(path))){return Map.<String,Object>of("path",path,"names",files.map(f->root.relativize(f).toString().replace('\\','/')).filter(n->n.endsWith(ending)).sorted().limit(5000).toList());}
                }catch(IOException error){throw new IllegalArgumentException("menu_config_missing");}}).whenComplete((o,error)->{if(error!=null)result.completeExceptionally(new IllegalArgumentException("menu_config_missing"));else result.complete(o);});return;
            }
            case "teleport"->{ // the server finds the ground at x, z
                double x=r.get("x").getAsDouble(),z=r.get("z").getAsDouble();if(!Double.isFinite(x)||!Double.isFinite(z)||Math.abs(x)>12000||Math.abs(z)>6000)throw new IllegalArgumentException("menu_position");
                teleport(s,new TeleportCommands.Request(new World.Vec(x,200,z),null,true),"Телепортация выполнена.");result.complete(Map.of("done",true));return;
            }
            case "info"->{
                var info=new LinkedHashMap<String,Object>();info.put("player",s.grant.name());info.put("mode",s.gameplayMode.name());info.put("blocks",s.blockEditing);info.put("faction",s.faction);info.put("x",s.pos[0]);info.put("y",s.pos[1]);info.put("z",s.pos[2]);info.put("yaw",s.yaw);
                info.put("commands",CommandSupport.COMMANDS);var state=environment.state();info.put("weather",state.weather().wireName());info.put("hour",(Math.floorMod(state.worldTime(),24000L)/1000d+6)%24);info.put("emission",ejection.active()?ejection.phase().name():"");info.put("emissionNext",emissions==null||!emissions.scheduled()?0:emissions.nextStart);
                var traderRows=new ArrayList<Map<String,Object>>();for(var t:living.traders())traderRows.add(Map.of("name",t.name(),"kind",t.trader(),"x",t.at().x(),"y",t.at().y(),"z",t.at().z()));info.put("traders",traderRows);info.put("dens",living.activeDens());info.put("patrols",living.activePatrols());info.put("tools",menuTools(s));info.put("mutants",List.of(MobVisuals.keys().split(", ")));
                CompletableFuture.supplyAsync(warps::list).whenComplete((list,error)->{var rows=new ArrayList<Map<String,Object>>();if(error==null)list.forEach((n,at)->rows.add(Map.of("name",n,"x",at.x(),"y",at.y(),"z",at.z())));info.put("warps",rows);result.complete(info);});return;
            }
            case "remove"->adminMenu.remove(ch,menuInt(r,"set",0,AdminMenu.SETS-1));
            case "load"->{byte[][] rows=adminMenu.set(ch,menuInt(r,"set",0,AdminMenu.SETS-1));for(int i=0;i<rows.length;i++)menuSlot(s,i,rows[i]);menuRemember(s);}
            default->throw new IllegalArgumentException("menu_action");
        }
        result.complete(menuState(s));
    }
    private static float menuFactor(com.google.gson.JsonObject r,String key){float v=r.get(key).getAsFloat();if(!(v>=.05f&&v<=20))throw new IllegalArgumentException("menu_factor");return v;}
    private static Map<String,Object> menuTools(Session s){return Map.of("noclip",s.noclip,"fly",s.flySpeed,"walk",s.walkSpeed,"flagFilter",s.flagFilter,"locationFilter",s.locationFilter,"flags",List.copyOf(s.shownFlags));}
    private void menuSlot(Session s,int slot,byte[] raw){
        CreativeGrantSlots slots=CreativeGiveHooks.of(this,s);if(slots==null)throw new IllegalArgumentException("menu_slots_unavailable");
        slots.echo(slot,raw);if(administrator(s))menuSend(s,slot,raw);
    }
    private void menuSend(Session s,int slot,byte[] raw){enqueueOrRetire(s,Wire.dynamic(szserver.client.NativeAdminPackets.ECHO_CLASS,Wire.bytes(out->{out.writeInt(slot);out.writeBoolean(raw==null);if(raw!=null)out.write(raw);})));}
    /** Stores the menu slots of a session; the Rust client never sends them back. */
    private void menuRemember(Session s){
        CreativeGrantSlots slots=CreativeGiveHooks.of(this,s);if(slots==null||adminMenu==null)return;byte[][] rows=adminMenu.slots(character(s));boolean changed=false;
        for(int i=0;i<rows.length;i++){byte[] now=slots.nativeStack(i);if(!Arrays.equals(now,rows[i])){rows[i]=now;changed=true;}}
        if(changed)adminMenu.store();
    }
    /** Rust client entering ADMIN mode: it ignores creative slots before that, so send all of them now. */
    private void menuEnter(Session s){
        CreativeGrantSlots slots=CreativeGiveHooks.of(this,s);if(slots==null||adminMenu==null)return;byte[][] rows=adminMenu.slots(character(s));
        for(int i=0;i<rows.length;i++){if(slots.nativeStack(i)==null&&rows[i]!=null)slots.echo(i,rows[i]);byte[] raw=slots.nativeStack(i);if(raw!=null)menuSend(s,i,raw);}
    }
    private Map<String,Object> menuState(Session s){
        CreativeGrantSlots slots=CreativeGiveHooks.of(this,s);byte[][] rows=adminMenu.slots(character(s));var cells=new ArrayList<Map<String,Object>>();
        for(int i=0;i<AdminMenu.SLOTS;i++){byte[] raw=slots==null?null:slots.nativeStack(i);if(raw==null&&rows[i]!=null){raw=rows[i];if(slots!=null)slots.echo(i,raw);}if(raw!=null)cells.add(AdminMenu.view(i,raw));}
        return Map.of("player",s.grant.name(),"mode",s.gameplayMode.name(),"slots",cells,"sets",new ArrayList<>(adminMenu.sets(character(s))),"ejection",ejection.active(),"selected",s.creativeSelected);
    }
    private BaseScreens baseScreens;private SavePoints savePoints;
    /** The last base visited is the place to come back to after death. */
    private void visited(Session s,String base){
        if(s.knock.rested())knockState(s);
        var place=savePoints.of(base,s.faction);if(place==null||!s.ready||s.hp<=0||s.respawning||s.choosingFaction||place.equals(point(spawn(s))))return;
        locations.setSpawn(character(s),place).whenComplete((saved,failure)->{if(failure!=null)System.err.println("[savepoints] "+failure.getMessage());});
    }
    /** The Frost Fighters stand far from any base and belong to nobody. */
    private String npcFaction(World.View bot){return Services.of(living.traderOf(bot.id()))==Services.RECEIVER?BaseScreens.NEUTRAL:baseScreens.faction(bot.x(),bot.z());}
    private boolean hasBarters(String trader){try{return Traders.bartersEnabled&&!traders.stock(trader).barters().isEmpty();}catch(RuntimeException unknownTrader){return false;}}
    /** Traders on the PDA map. */
    private void traderMarkers(Session s){if(living!=null&&baseScreens!=null)enqueue(s,0,Wire.dynamic("1854024871",baseScreens.markers(serviceSpots(),this::hasBarters)));}
    /** Player attribute "nvd": the goggles are switched on. The game shows it to the player alone; a base switches them off. */
    private static final int NIGHT_VISION=206;
    private long nightVisionSwitches;
    static final int OWN_ATTRIBUTE=1772;
    /** The client changed one of its own attributes: {u16 id; i32 length; u8 absent; value}, kit ids. */
    static Boolean ownSwitch(byte[] body,int attribute){
        return body.length==8&&ByteBuffer.wrap(body).getShort()==attribute?body[6]==0&&body[7]!=0:null;
    }
    private void ownAttribute(Session s,byte[] body){
        Boolean near=ownSwitch(body,RustVoice.NEAR_ATTRIBUTE),goggles=ownSwitch(body,NIGHT_VISION),aim=ownSwitch(body,201);
        if(near!=null)s.nearVoice=near;
        if(goggles!=null)nightVision(s,goggles);
        if(aim!=null&&s.ready){s.aimReported=true;aim(s,aim);}
    }
    private void nightVision(Session s,boolean on){
        if(s.nightVision!=on){s.nightVision=on;nightVisionSwitches++;}
    }
    private void aim(Session s,boolean pressed){
        boolean aiming=pressed&&!s.holstered&&s.hp>0&&(!piloting(s)||vehicleActions.windowFire(s,System.nanoTime()));s.animation.aim(aiming);
        enqueue(s,0,GamePackets.attributes(tick,0,Map.of(201,new byte[]{(byte)(aiming?1:0)})));
        for(Session other:sessions.values())if(other!=s&&other.ready)enqueue(other,0,GamePackets.attributes(tick,s.entity,Map.of(201,new byte[]{(byte)(aiming?1:0)})));
    }
    /** The admin menu window of a Rust player opens only after /mode admin. */
    private boolean menuOn(Session s){return playerRules.entitled(character(s))&&(s.menu||administrator(s));}
    private boolean administrator(Session s){return playerRules.entitled(character(s))&&s.gameplayMode==PlayerRules.Mode.ADMIN;}
    private void sendPermissions(Session s,boolean edge){if(s.rust)enqueue(s,0,GamePackets.attributes(tick,0,Map.of(10000+RustEntities.LOOT_ALLOWED,new byte[]{1})));boolean entitled=playerRules.entitled(character(s)),effective=administrator(s);if(edge&&effective)enqueue(s,0,Wire.concat(szserver.client.PermissionPackets.refresh(++tick,0,entitled,false),szserver.client.PermissionPackets.refresh(tick,1,entitled,false)));enqueue(s,0,Wire.concat(szserver.client.PermissionPackets.refresh(++tick,0,entitled,effective),szserver.client.PermissionPackets.refresh(tick,1,entitled,effective),szserver.client.PermissionPackets.capabilities(effective),GamePackets.developerPermissions(playerRules.editor(character(s),worldEditors))));}
    private void changeMode(Session s,byte[] body){try{PlayerRules.Mode selected=playerRules.requested(character(s),PlayerRules.decode(body));if(s.gameplayMode==selected)return;
        // The Rust client digs with the left button in this mode; its menus work without it.
        if(s.rust&&selected==PlayerRules.Mode.ADMIN&&!s.blockEditing){enqueue(s,0,GamePackets.chat("Включить меню администратора: /mode admin. Строить и ломать блоки: сначала /blocks on"));return;}
        if(inventories.busy(character(s)))throw new IllegalArgumentException("gameplay_mode_busy");if(selected!=PlayerRules.Mode.STALKER){releaseAnomalies(s);if(s.knock.down()){standUp(s,1);s.knock.rested();}}s.gameplayMode=selected;if(s.reloadAt!=0)enqueue(s,0,Wire.dynamic("365014982",new byte[0]));s.reloadAt=0;s.swing=null;s.animation.reset();sendPermissions(s,false);if(s.rust){if(selected==PlayerRules.Mode.ADMIN)menuEnter(s);adminMenu.changed(character(s),s.grant.name());}enqueue(s,0,GamePackets.attributes(++tick,0,Map.of(208,Wire.bytes(out->out.writeInt(0)),209,new byte[]{0},201,new byte[]{0})));loadout(s);}catch(IllegalArgumentException error){enqueue(s,0,GamePackets.chat(error.getMessage()));}}
    private void sendEffects(Session s,List<CharacterEffects.Effect> removed,Collection<CharacterEffects.Effect> added){
        long now=System.currentTimeMillis();
        enqueueOrRetire(s,inventories.medicineEffects(++tick,removed,added,s.effects.suppressed(medicines,now),now));
    }
    private void sendPulseEffects(Session s,List<CharacterEffects.Effect> removed,Collection<CharacterEffects.Effect> added){if(!s.ready)return;enqueueOrRetire(s,GamePackets.effects(++tick,removed,added,medicines,statOrdinals,System.currentTimeMillis(),instantEffectKind));}
    private void clearSickness(Session s){syncAreaEffects(s,List.of(),System.currentTimeMillis());s.selectedAreas=List.of();s.sickness=SicknessState.EMPTY;s.sicknessExposure=Map.of();s.hazard=Map.of();sendSickness(s,false);}
    // containers, stashes, herbs, dig spots, safes, chests
    private BaseSounds baseSounds;
    /** Folder of the unpacked game assets next to the config archive, or null. */
    private static Path soundAssets(){
        String live=System.getProperty("szserver.gameAssets","");return live.isEmpty()?null:Path.of(live);
    }
    /** Sound points of the map, loaded in the background. */
    private java.util.concurrent.CompletableFuture<szserver.world.MapSounds> mapSounds(){
        var ready=new java.util.concurrent.CompletableFuture<szserver.world.MapSounds>();if(regions==null){ready.complete(szserver.world.MapSounds.of(Map.of()));return ready;}
        Path map=regions.mapFolder();var reader=new Thread(()->{try{ready.complete(szserver.world.MapSounds.load(map));}catch(Throwable failure){ready.completeExceptionally(failure);}},"map-sounds");reader.setDaemon(true);reader.start();return ready;
    }
    private BaseSounds.Speaker speaker(World.View bot,int entity){return new BaseSounds.Speaker(bot.id(),entity,bot.x(),bot.y(),bot.z(),living.traderOf(bot.id()),living.speaker(bot.id()),living.name(bot.id()));}
    private void advanceBaseSounds(){
        baseSounds.tick(readySessions(),v->{Session s=(Session)v;return s.teleport==null?s.pos:null;},living.traders(),living.bases(),()->{
            var out=new ArrayList<BaseSounds.Speaker>();for(World.View bot:world.snapshot().entities()){Integer entity=botEntities.get(botKey(bot));if(entity!=null&&bot.health()>0&&living.speaker(bot.id())!=null)out.add(speaker(bot,entity));}return out;
        },(v,speaker)->((Session)v).bots.stream().anyMatch(k->k.id().equals(speaker.id())),(v,frame)->enqueue((Session)v,0,frame),System.currentTimeMillis());
    }
    /** Steps of other players, people and monsters: no client plays them by itself. */
    private Footsteps footsteps;
    private void advanceFootsteps(long now){
        var ears=new ArrayList<Session>();for(Session s:sessions.values())if(s.ready&&s.teleport==null)ears.add(s);
        var walkers=new ArrayList<Footsteps.Walker>();
        for(Session s:ears){
            if(s.hp<=0||s.respawning||vehicles.driving(s)!=null||ears.stream().noneMatch(e->e!=s&&near(e,s.pos[0],s.pos[1],s.pos[2])))continue;
            walkers.add(new Footsteps.Walker(s,false,s.pos[0],s.pos[1],s.pos[2],s.posture.locomotion(),s.motion.ground(),s.mode==5));
        }
        if(!ears.isEmpty())for(World.View bot:world.snapshot().entities()){
            if(bot.health()<=0||ears.stream().noneMatch(e->near(e,bot.x(),bot.y(),bot.z())))continue;
            walkers.add(new Footsteps.Walker(bot.id(),MobVisuals.species(bot.id())!=null,bot.x(),bot.y(),bot.z(),bot.posture()==1?Footsteps.CROUCHING:Footsteps.STANDING,bot.grounded(),false));
        }
        footsteps.tick(walkers,(walker,frame)->{for(Session e:ears)if(e!=walker.key()&&near(e,walker.x(),walker.y(),walker.z())&&(walker.key() instanceof Session||e.bots.stream().anyMatch(k->k.id().equals(walker.key()))))enqueue(e,0,frame);},now);
    }
    /** A sound of a player that no client plays for others. */
    private void heard(Session s,String name,boolean himself){
        if(name==null)return;byte[] frame=Footsteps.sound(name,s.pos[0],s.pos[1],s.pos[2],1);playerSounds++;
        for(Session e:sessions.values())if(e.ready&&(e!=s||himself)&&near(e,s.pos[0],s.pos[1],s.pos[2]))enqueueOrRetire(e,frame);
    }
    private long playerSounds;
    /** 0 where the ground is not loaded. */
    private static int block(World w,int x,int y,int z){try{return Math.max(0,w.voxel(new World.Block(x,y,z)));}catch(IllegalArgumentException missing){return 0;}}
    private static boolean near(Session ear,double x,double y,double z){double a=ear.pos[0]-x,b=ear.pos[1]-y,c=ear.pos[2]-z;return a*a+b*b+c*c<=Footsteps.RANGE*Footsteps.RANGE;}
    /** Attribute "pers.stor.avail". */
    private static final int STORAGE_HERE=95;
    private WorldEvents worldEvents;private LootContainers loot;private java.util.concurrent.CompletableFuture<szserver.world.LootMapIndex> lootIndex;private LootTables lootTables;private Path lootState;private String lootError="";
    /** null = no data for it. */
    private NewYear newYear;private volatile NewYear newYearPlan;
    private Artefacts artefacts;private java.util.concurrent.CompletableFuture<Artefacts> artefactPlan;
    private NewYearTree newYearTree;private final TreeHost treeHost=new TreeHost();
    private final class TreeHost implements NewYearTree.Host{
        /** Given items whose world save is still to come. */
        private final Set<Runnable> arrived=new LinkedHashSet<>();
        private Session s(Object viewer){return (Session)viewer;}
        public boolean rust(Object v){return s(v).rust;}
        public UUID character(Object v){return GameServer.this.character(s(v));}
        public String name(Object v){return s(v).grant.name();}
        public double[] position(Object v){return s(v).pos;}
        public byte[] scene(double x,double z,boolean last){return treeScene(x,z,last);}
        public void send(Object v,byte[] frames){enqueueOrRetire(s(v),frames);}
        public void attributes(Object v,Map<Integer,byte[]> values){enqueueOrRetire(s(v),GamePackets.attributes(++tick,0,values));}
        public Map<Integer,Integer> backpack(Object v){var out=new TreeMap<Integer,Integer>();inventory(s(v)).items().forEach((a,i)->{if(a.inBackpack())out.merge(i.id(),i.count(),Integer::sum);});return out;}
        public void take(Object v,Map<Integer,Integer> items,Runnable done,java.util.function.Consumer<String> failed){
            var wanted=new TreeMap<>(items);inventories.edit(character(v),(mine,factory)->TradePlans.remove(mine,wanted,i->true).changes(),plan->{try{inventoryChanged(s(v),plan,()->{});}finally{done.run();saveSoon();}},failed);}
        public void give(Object v,List<LootTables.Drop> items,boolean storage,String why,Runnable done,java.util.function.Consumer<String> failed){
            UUID ch=character(v);String name=name(v);
            java.util.function.Consumer<Inventory.Plan> placed=plan->{try{inventoryChanged(s(v),plan,()->{});}finally{saved(done);}};
            java.util.function.Consumer<String> full=error->{
                if(!Set.of("inventory_full","storage_full").contains(error)){failed.accept(error);return;}
                inventories.createDrops(items,things->{delivered(post.send(null,"",ch,name,MailPackets.DAILY_REWARDS,why,storage?"В личном хранилище нет места.":"В рюкзаке нет места.",0,things,System.currentTimeMillis()));saved(done);},failed);};
            if(!storage){inventories.gather(ch,items,placed,full);return;}
            inventories.edit(ch,(mine,factory)->{
                var changes=new LinkedHashMap<Inventory.Address,ItemStack>();var step=mine;
                for(var stack:inventories.makeStacks(factory,items,512)){var plan=step.store(stack);changes.putAll(plan.changes());step=plan.after();}
                return changes;
            },placed,full);
        }
        /** Tells the tree when the items are saved with the world, so a crash cannot lose them. */
        private void saved(Runnable done){arrived.add(done);market.confirm(()->{if(arrived.remove(done))done.run();});}
        private void saveSoon(){market.confirm(()->{});}
        void close(){for(var done:List.copyOf(arrived))done.run();arrived.clear();}
        public long balance(Object v,String currency){return currencyBalance(character(v),currency);}
        public boolean spend(Object v,String currency,long amount){if(!currencySpend(character(v),currency,amount))return false;pushCurrency(s(v),character(v),currency);saveSoon();return true;}
        public void earn(Object v,String currency,long amount){economy.earnCurrency(character(v),currency,amount);pushCurrency(s(v),character(v),currency);enqueueOrRetire(s(v),NativeSocialPackets.currencyEarned(currency,amount));saveSoon();}
        public void showBalance(Object v,String currency){pushCurrency(s(v),character(v),currency);}
        public List<LootTables.Drop> bag(String name,JsonObject state,Random random){return inventories.lootboxes().bag(name,state,random).stream().map(p->new LootTables.Drop(p.id(),p.count(),p.metadata(),p.tags())).toList();}
        public long now(){return System.currentTimeMillis();}
        public Random random(){return ThreadLocalRandom.current();}
    }
    /** Chunks around a point, the nearest first: int number, then every chunk. null = some are still loading. */
    private byte[] treeScene(double x,double z,boolean last){
        int cx=(int)Math.floor(x/16),cz=(int)Math.floor(z/16),missing=0,size=0;var parts=new ArrayList<byte[]>();
        var order=new ArrayList<int[]>();for(int a=-4;a<=4;a++)for(int b=-4;b<=4;b++)if(a*a+b*b<=18)order.add(new int[]{a,b});
        order.sort(Comparator.comparingInt(o->o[0]*o[0]+o[1]*o[1]));
        for(int[] o:order){
            var chunk=terrainProjection.prepared(cx+o[0],cz+o[1]);if(chunk==null){if(++missing>=16)break;continue;}
            byte[] body=chunk.body();if(size+body.length>SCENE_BYTES)break;size+=body.length;parts.add(body);
        }
        if(missing>0&&!last)return null;
        return Wire.bytes(o->{o.writeInt(parts.size());for(byte[] part:parts)o.write(part);});
    }
    /** Fits into the queue of a player beside the rest of the game. */
    private static final int SCENE_BYTES=1_300_000;
    private void prepareLoot(Path data,Map<String,szserver.world.SceneRegistry.Definition> definitions){
        prepareVisitors(data);
        newYearTree=new NewYearTree(economyConfigs,()->ItemResources.definitions(economyConfigs),data.resolve("new-year-tree.json"),treeHost);
        if(!newYearTree.on())System.err.println("[new year tree] "+newYearTree.status().get("error"));
        if(regions==null){lootError="no map";return;}
        lootState=data.resolve("loot-state.json");Path map=regions.mapFolder(),cache=data.resolve("loot-index.bin");
        lootTables=new LootTables(economyConfigs,economy,name->{var d=definitions.get(name);return d==null?null:d.definition();},p->worldLoot==null?null:worldLoot.locationKey(p[0],p[1]),data.resolve("loot-containers.json"));
        var ready=new java.util.concurrent.CompletableFuture<szserver.world.LootMapIndex>();lootIndex=ready;var artefactReady=new java.util.concurrent.CompletableFuture<Artefacts>();artefactPlan=artefactReady;
        var reader=new Thread(()->{try{var index=szserver.world.LootMapIndex.load(map,cache);
            try{artefactReady.complete(new Artefacts(index,lootTables,economyConfigs,p->worldLoot==null?null:worldLoot.locationKey(p[0],p[1]),new ArtefactHost(),data.resolve("artefacts.json"),data.resolve("artefacts-state.json")));}catch(Throwable failure){artefactReady.completeExceptionally(failure);}
            try{newYearPlan=new NewYear(regions.newYear(),lootTables,index,p->worldLoot==null?null:worldLoot.locationKey(p[0],p[1]),p->worldLoot==null?null:worldLoot.locationName(p[0],p[1]),data.resolve("new-year.json"));}
            catch(java.io.FileNotFoundException none){ // an edition without the event data
            }catch(Exception missing){System.err.println("[new year] "+missing);}
            ready.complete(index);}catch(Throwable failure){artefactReady.completeExceptionally(failure);ready.completeExceptionally(failure);}},"loot-index");reader.setDaemon(true);reader.start(); // about 8 s without the cache file
    }
    private List<Session> readySessions(){return sessions.values().stream().filter(s->s.ready).toList();}
    private final class ArtefactHost implements Artefacts.Host{
        public double[] position(Object viewer){Session s=(Session)viewer;return s.ready&&s.hp>0&&!s.respawning&&s.teleport==null?s.pos:null;}
        public void spawn(Object viewer,List<Artefacts.Drop> drops,java.util.function.Consumer<Set<UUID>> done,java.util.function.Consumer<String> failed){inventories.spawnWorldItems(character((Session)viewer),itemWorld,drops,done,failed);}
        public int view(){return chunkSettings.distance()*16;}
        public boolean room(int items){return inventories.roomForWorldItems(items);}
    }
    /** Slot of the item in the hands, taken from the wheel or worn as equipment. */
    private Inventory.Address heldSlot(Session s){return s.handOverride!=null?s.handOverride.address():s.holstered?null:new Inventory.Address(0,s.handContainer,0);}
    /** Used up share of the battery by item, read once per item state; not read yet = charged. */
    private final Map<ItemStack,Double> batteries=new WeakHashMap<>();
    private boolean charged(ItemStack item){
        if(!item.stateful())return true;Double lost=batteries.get(item);if(lost==null){batteries.put(item,0d);inventories.worn(item,value->batteries.put(item,value));return true;}return lost<1;
    }
    /** A metal detector in the hands uses one unit of its battery per second (energy_per_second_active_scan), in the backpack none. */
    private static final int SCAN_STEP=10;
    private void drainDetectors(long now){
        for(Session s:readySessions()){
            var at=s.hp>0&&!s.respawning&&s.teleport==null?heldSlot(s):null;var item=at==null?null:inventory(s).at(at);
            if(item==null||!LootTables.metalDetector(item.id())||!charged(item)){s.scanDrain=0;continue;}
            if(s.scanDrain==0){s.scanDrain=now+SCAN_STEP*1000;continue;}if(now<s.scanDrain)continue;s.scanDrain=now+SCAN_STEP*1000;
            inventories.wearDetector(character(s),at,item,SCAN_STEP,plan->inventoryChanged(s,plan,()->{}),why->{});
        }
    }
    private void advanceLoot(){
        if(newYearTree!=null)newYearTree.tick(readySessions(),System.currentTimeMillis());
        if(artefactPlan!=null&&artefactPlan.isDone()){try{artefacts=artefactPlan.join();}catch(RuntimeException failure){lootError="artefacts: "+failure.getCause();System.err.println("[artefacts] "+failure.getCause());}artefactPlan=null;}
        if(artefacts!=null&&newYear!=null&&storm!=null)artefacts.storm(newYear.rewards,storm.active()?storm.start:0,storm.end());
        if(artefacts!=null&&!ejection.active()&&emissions!=null)artefacts.tick(readySessions(),emissions.lastEnd,System.currentTimeMillis());
        if(loot==null){
            if(lootIndex==null||!lootIndex.isDone())return;
            try{mapIndex=lootIndex.join();loot=new LootContainers(mapIndex,lootTables,new LootHost(),lootState,new Random());
                newYear=newYearPlan;if(newYear!=null)loot.newYear(newYear,readySessions());
                prepareStormEvents();prepareSignals();
                for(Session s:readySessions())for(long chunk:s.chunks)loot.chunkShown(s,chunk);}
            catch(RuntimeException failure){Throwable cause=failure.getCause()==null?failure:failure.getCause();lootError=String.valueOf(cause);System.err.println("[loot] "+cause);}
            lootIndex=null;return;
        }
        var ready=readySessions();
        long now=System.currentTimeMillis();drainDetectors(now);
        for(LivingWorld.Cleared clear;(clear=living.cleared.poll())!=null;){
            var den=clear.den();var at=den.at();
            boolean people=den.kind()==WorldCamps.Kind.FIGHTER,stormy=den.post().equals(WorldCamps.STORM);if(stormy&&stormEvents!=null)stormEvents.cleared(den.id(),now);
            for(Session s:ready){
                if(sessions.get(s.address)!=s||s.hp<=0||s.respawning||s.teleport!=null||Math.hypot(s.pos[0]-at.x(),s.pos[2]-at.z())>=90||people&&!fighterEnemy(den.species(),s))continue;
                UUID ch=character(s);
                // Reputation comes when the box is opened; without a box right away.
                java.util.function.Consumer<Object> opened=viewer->{var winner=(Session)viewer;if(reputation!=null&&worldLoot!=null)reputationGain(winner,reputation.den(ch,winner.faction,worldLoot.locationKey(at.x(),at.z())));};
                if(contracts!=null&&!people&&(!stormy||den.kind()==WorldCamps.Kind.ZOMBIE))contractProgress(s,contracts.onDen(ch,den.species().isEmpty()?null:den.species(),den.kind().name().toLowerCase(Locale.ROOT),worldLoot==null?null:worldLoot.locationName(at.x(),at.z())));
                if(!lootTables.flag("enabled")){opened.accept(s);continue;}
                var drops=lootTables.den(at.x(),at.z(),den,clear.kills(),java.util.concurrent.ThreadLocalRandom.current());
                if(newYear!=null){drops=new ArrayList<>(drops);drops.addAll(newYear.den(den,clear.kills(),java.util.concurrent.ThreadLocalRandom.current()));drops=LootTables.merge(drops);}
                if(!drops.isEmpty()&&loot.campCleared(s,clear,drops,now,opened))continue;
                opened.accept(s);if(drops.isEmpty())continue;
                // Custom maps may have no reward-box template. Keep the same roll and native item tags.
                String recipient=s.grant.name();var source=loot;
                inventories.createDrops(drops,items->{
                    var letter=post.send(null,"",ch,recipient,MailPackets.DAILY_REWARDS,"Награда за зачистку",den.name(),0,items,System.currentTimeMillis());
                    source.mailed();delivered(letter);
                },why->{lootError="den "+den.id()+": "+why;enqueueOrRetire(s,GamePackets.chat("Не удалось отправить награду за зачистку."));});
            }
        }
        advanceCarried(now);
        if(newYear!=null)loot.giftsChanged(newYear.tick(now,storm!=null&&storm.active(),java.util.concurrent.ThreadLocalRandom.current()));
        loot.tick(ready,now);
        if(signals!=null&&now>=signalsAt){signalsAt=now+500;signals.tick(ready);}
    }
    /** Dead players whose carried loot still has to fall out. */
    private record Fallen(Session who,double[] at,long until){}
    private final Map<UUID,Fallen> fallen=new HashMap<>();private long carriedAt;
    private void advanceCarried(long now){
        if(now<carriedAt)return;carriedAt=now+500;
        for(var it=fallen.entrySet().iterator();it.hasNext();){
            var e=it.next();var f=e.getValue();if(f.until()<now||!loot.sackPossible()||inventories.creative(e.getKey())){it.remove();continue;}
            it.remove();var drops=new ArrayList<LootTables.Drop>();
            inventories.edit(e.getKey(),(mine,items)->CarriedLoot.lost(mine,items,f.who().grant.name(),drops),plan->{
                loot.sack(e.getKey(),f.who().grant.name(),f.at(),drops,System.currentTimeMillis());
                if(sessions.get(f.who().address)==f.who())inventoryChanged(f.who(),plan,()->syncQuests(f.who(),false));
            },why->{if("inventory_busy".equals(why))fallen.putIfAbsent(e.getKey(),f);else if(!"nothing_to_do".equals(why))lootError="carried: "+why;});
            return;
        }
        for(Session s:readySessions())if(s.secureLoot&&s.inBase){
            s.secureLoot=false;inventories.edit(character(s),CarriedLoot::secured,plan->inventoryChanged(s,plan,()->{}),why->{if("inventory_busy".equals(why))s.secureLoot=true;else if(!"nothing_to_do".equals(why))lootError="secured: "+why;});
        }
    }
    /** Player attribute "mine.cobj": what the metal detector points at. */
    static final int DETECTOR_TARGET=153;
    private final class LootHost implements LootContainers.Host{
        public void send(Object viewer,byte[] frames){enqueueOrRetire((Session)viewer,frames);}
        public boolean visible(Object viewer,long chunk){Session s=(Session)viewer;return sessions.get(s.address)==s&&s.ready&&s.chunks.contains(chunk);}
        public Collection<?> viewers(long chunk){return sessions.values().stream().filter(s->s.ready&&s.chunks.contains(chunk)).toList();}
        public double[] position(Object viewer){Session s=(Session)viewer;return sessions.get(s.address)==s&&s.ready&&s.hp>0&&!s.respawning&&s.teleport==null?s.pos:null;}
        public UUID character(Object viewer){return GameServer.this.character((Session)viewer);}
        public String name(Object viewer){return ((Session)viewer).grant.name();}
        public String faction(Object viewer){return ((Session)viewer).faction;}
        public boolean carries(Object viewer,int item){for(var e:inventory((Session)viewer).items().entrySet())if(e.getKey().aggregate()<2&&e.getValue().id()==item)return true;return false;}
        public int detecting(Object viewer,int item){
            Session s=(Session)viewer;var hands=heldSlot(s);int best=0;
            for(var e:inventory(s).items().entrySet())if(e.getKey().aggregate()<2&&e.getValue().id()==item&&charged(e.getValue()))best=Math.max(best,e.getKey().equals(hands)?2:1);
            return best;
        }
        public void detector(Object viewer,double[] at){Map<Integer,byte[]> target=new HashMap<>();target.put(DETECTOR_TARGET,at==null?null:Wire.bytes(o->{for(double v:at)o.writeFloat((float)v);}));send(viewer,GamePackets.attributes(tick,0,target));}
        public void give(Object viewer,List<LootTables.Drop> drops,Runnable done,java.util.function.Consumer<String> failed){
            Session s=(Session)viewer;
            if(position(viewer)==null){failed.accept("player_unavailable");return;}
            inventories.gather(character(s),drops,plan->{try{inventoryChanged(s,plan,()->syncQuests(s,false));}finally{done.run();}},failed);
        }
        public void take(Object viewer,int item,int count,Runnable done,java.util.function.Consumer<String> failed){Session s=(Session)viewer;inventories.takeFactory(character(s),item,count,plan->{try{inventoryChanged(s,plan,()->{});}finally{done.run();}},failed);}
        public void move(Object viewer,Inventory.Address from,Inventory.Address to,int count,boolean split,Runnable done,java.util.function.Consumer<String> failed){Session s=(Session)viewer;
            inventories.mutate(character(s),i->i.move(from,to,count,split),plan->{try{inventoryChanged(s,plan,()->{});}finally{done.run();}},failed);}
        public void backpack(Object viewer){Session s=(Session)viewer;send(s,InventoryPackets.snapshot(inventory(s),0,1,0));}
        public void say(Object viewer,String text){send(viewer,GamePackets.chat(text));}
        public void emptied(int body){corpseDespawn(corpses.retire(searchable.get(body)));}
        public boolean grounded(Object viewer,double[] at){Session s=(Session)viewer;return groundItemChunkVisible(s,new World.Vec(at[0],at[1],at[2]))&&actorChunkReady(s,at[0],at[2]);}
        public int entity(){return entityIds.corpse();}
        public void release(int entity){entityIds.release(entity);}
        public int handle(UUID object){return terrainProjection.sceneHandle(object);}
        public int tick(){return ++tick;}public int world(){return 1;}
        private ItemStack one(int item){return new ItemStack(item,1,0,new byte[0]);}
        public int width(int item){return inventories.catalog().width(one(item));}public int height(int item){return inventories.catalog().height(one(item));}public int limit(int item){return inventories.catalog().limit(one(item));}
    }
    // signals: wide range scanner, short range detector, box at the place
    private Signals signals;private long signalsAt;private String signalError="";
    private void prepareSignals(){
        try(var in=GameServer.class.getResourceAsStream("signal-places.txt")){
            if(in==null)return; // an edition without the places
            var items=Economy.parseJson5("{\"all\":"+GameResources.readString(economyConfigs.resolve("assets/anomalies/items/scanners.json"))+"}").getAsJsonArray("all");
            var places=Signals.places(new String(in.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8)).stream().filter(p->mapIndex.get(p.id())!=null).toList();
            signals=new Signals(new SignalHost(Signals.detectors(items)),places,Signals.devices(items),Signals.Rules.DEFAULT,System::currentTimeMillis,new Random());
        }catch(java.io.IOException|RuntimeException broken){signalError=String.valueOf(broken);System.err.println("[signals] "+broken);}
    }
    private final class SignalHost implements Signals.Host{
        private final Map<Integer,Signals.Detector> detectors;SignalHost(Map<Integer,Signals.Detector> detectors){this.detectors=detectors;}
        public void send(Object viewer,byte[] frames){enqueueOrRetire((Session)viewer,frames);}
        public double[] position(Object viewer){Session s=(Session)viewer;return sessions.get(s.address)==s&&s.ready&&s.hp>0&&!s.respawning&&s.teleport==null?s.pos:null;}
        public UUID character(Object viewer){return GameServer.this.character((Session)viewer);}
        public Signals.Scanner scanner(Object viewer){var d=((Session)viewer).scanner;return d==null?null:new Signals.Scanner(d.item().id(),d.identity(),SignalPackets.used(d.item().state()));}
        /** Slot of the detector in the hands, taken from the wheel or worn as equipment. */
        private Inventory.Address slot(Session s){return heldSlot(s);}
        public Signals.Detector detector(Object viewer){Session s=(Session)viewer;var at=slot(s);var item=at==null?null:inventory(s).at(at);var d=item==null?null:detectors.get(item.id());return d!=null&&charged(item)?d:null;}
        public void spend(Object viewer,Signals.Scanner scanner,double energy,Runnable done,java.util.function.Consumer<String> failed){
            Session s=(Session)viewer;var d=s.scanner;if(d==null){failed.accept("no_scanner");return;}
            inventories.rewrite(character(s),d.address(),d.item(),old->old.state(SignalPackets.withUsed(old.state(),SignalPackets.used(old.state())+energy,d.identity())),plan->{inventoryChanged(s,plan,()->{});done.run();},failed);
        }
        public void wear(Object viewer,Signals.Detector detector){
            Session s=(Session)viewer;var at=slot(s);var item=at==null?null:inventory(s).at(at);if(item==null||detector.wear()<=0)return;
            inventories.wearDetector(character(s),at,item,detector.wear(),plan->inventoryChanged(s,plan,()->{}),why->signalError="wear: "+why);
        }
        public boolean reveal(Object viewer,Signals.Place place,long until,java.util.function.Consumer<Object> taken){
            return loot!=null&&loot.signal(viewer,place.id(),"Сигнал",lootTables.signal(place.loot(),place.filler(),java.util.concurrent.ThreadLocalRandom.current()),System.currentTimeMillis(),until,taken);
        }
        public void say(Object viewer,String text){send(viewer,GamePackets.chat(text));}
        public void answer(Object viewer,UUID scanner,int result){Session s=(Session)viewer;if(!s.rust)return;byte[] frame=s.dialect.scanAnswer(s.rustPeer,scanner,result);if(frame!=null)s.lanes[0].queued.append(frame);}
        /** Reputation "signal_activation" of the game. */
        public void taken(Object viewer,Signals.Place place){Session s=(Session)viewer;if(reputation!=null)reputationGain(s,reputation.signal(character(s),s.faction,place.location()));}
    }
    private Hazards hazards;
    /** Zones within 32 m are queried off the tick; the dose is computed every tick. */
    private void advanceHazards(Session s,long wall){
        if(hazards==null||!hazards.enabled()||s.pos==null){s.hazard=Map.of();return;}
        double x=s.pos[0],y=s.pos[1]+.9*s.characterScale,z=s.pos[2];
        if(s.hazardQuery!=null&&s.hazardQuery.isDone()){try{s.hazardZones=s.hazardQuery.join();s.hazardCentre=s.hazardAsked;hazards.zones=s.hazardZones.size();}catch(RuntimeException failed){hazards.errors++;}s.hazardQuery=null;s.hazardAt=wall;}
        double moved=s.hazardCentre==null?1e9:Math.max(Math.abs(x-s.hazardCentre[0]),Math.max(Math.abs(y-s.hazardCentre[1]),Math.abs(z-s.hazardCentre[2])));
        if(s.hazardQuery==null&&wall-s.hazardAt>(moved>12?500:10_000)){s.hazardAsked=new double[]{x,y,z};hazards.queries++;try{s.hazardQuery=fpvMap.hazards(new szserver.world.SceneCollision.Box(x-32,y-32,z-32,x+32,y+32,z+32));}catch(RuntimeException busy){hazards.errors++;s.hazardAt=wall;}}
        s.hazard=moved>32?Map.of():hazards.doses(s.hazardZones,worldLoot==null?null:worldLoot.locationKey(x,z),x,y,z);
    }
    private void sendSickness(Session s,boolean force){
        if(!s.ready&&!force)return;var current=s.sickness.states();Set<String> kinds=new TreeSet<>(current.keySet());kinds.addAll(s.sicknessSent.keySet());for(var p:sicknessRules.profiles())if(force||s.sicknessExposure.containsKey(p.accumulation())||s.sicknessExposureSent.containsKey(p.accumulation())||s.hazard.containsKey(p.id())||s.hazardSent.containsKey(p.id()))kinds.add(p.kind());
        for(String kind:kinds){var p=sicknessRules.get(kind);var state=current.getOrDefault(kind,sicknessRules.empty(kind));var hazard=s.hazard.get(p.id());int level=hazard==null?1:hazard.level();float raw=Math.max(0,s.sicknessExposure.getOrDefault(p.accumulation(),0f))+(hazard==null?0:hazard.strength());float filtered=p.protectedDose(raw,s.stats.getOrDefault(p.protection(),0f),level);enqueueOrRetire(s,Wire.dynamic(SicknessPackets.UPDATE,SicknessPackets.body(p,state,filtered,raw,raw>0?level:0)));sicknessUpdates++;}
        s.sicknessSent=current;s.sicknessExposureSent=s.sicknessExposure;s.hazardSent=s.hazard;s.sicknessSendAt=System.currentTimeMillis()+200;
    }
    private void syncAreaEffects(Session s,List<AreaExposure.Contact> contacts,long now){
        var change=s.areaEffects.update(contacts,now);if(!s.ready||!change.changed())return;
        for(int at=0;at<change.removed().size();at+=16)enqueueOrRetire(s,GamePackets.effects(++tick,change.removed().subList(at,Math.min(at+16,change.removed().size())),List.of(),medicines,statOrdinals,now,continuousEffectKind));
        for(int at=0;at<change.added().size();at+=16)enqueueOrRetire(s,GamePackets.effects(++tick,List.of(),change.added().subList(at,Math.min(at+16,change.added().size())),medicines,statOrdinals,now,continuousEffectKind));
    }
    private void advanceSickness(Session s,long wall){
        if(s.gameplayMode!=PlayerRules.Mode.STALKER){if(!s.sickness.states().isEmpty()||!s.sicknessExposure.isEmpty()||!s.hazard.isEmpty()){clearSickness(s);refreshStats(s);savePlayerState(s);}return;}
        var contacts=AreaExposure.select(grenadeAreaScenes.contacts(grenadeAreas.states(),s.pos,CharacterScale.height(s.posture.locomotion(),s.characterScale),wall),areaRelations,areaActor(s),this::liveAreaOwner,AreaRelations.Mode.DEFAULT);syncAreaEffects(s,contacts,wall);boolean contactsChanged=!contacts.equals(s.selectedAreas);s.selectedAreas=contacts;var zone=inventories.medicineStats(contacts.stream().map(c->c.profile().stats()).toList());if(contactsChanged||!zone.equals(s.sicknessExposure)){float oldHp=s.hp,oldMax=s.maxHp;s.sicknessExposure=zone;refreshStats(s);if(s.hp!=oldHp||s.maxHp!=oldMax)vitals(s);}areaHealing(s,contacts,wall);Map<String,SicknessRules.State> after=new TreeMap<>();Map<String,Float> damage=new LinkedHashMap<>();boolean changed=false;
        advanceHazards(s,wall);advanceCold(s);
        for(var p:sicknessRules.profiles()){
            var hazard=s.hazard.get(p.id());
            var before=s.sickness.states().getOrDefault(p.kind(),sicknessRules.empty(p.kind()));float dose=s.sicknessExposure.getOrDefault(p.accumulation(),0f)+(hazard==null?0:hazard.strength());if(s.warm&&p.id().equals("frs")&&before.power()>0)dose-=(float)WARMTH;
            if(before.power()==0&&dose==0&&s.stats.getOrDefault(p.accumulation(),0f)<=0)continue;
            var step=sicknessRules.step(p.kind(),before,s.stats,dose,hazard==null?1:hazard.level(),hazard!=null);sicknessTicks++;if(step.after().power()>0)after.put(p.kind(),step.after());changed|=step.levelChanged();if(step.damage()>0)damage.put(p.kind(),step.damage());
        }
        var previous=s.sickness;var next=after.isEmpty()?SicknessState.EMPTY:new SicknessState(wall,after);s.sickness=next;if(!after.containsKey("BLEEDING"))s.bittenBy=null;if(changed)refreshStats(s);
        if(!next.equals(previous))savePlayerState(s);if((!after.equals(s.sicknessSent)||!s.sicknessExposure.equals(s.sicknessExposureSent)||!s.hazard.equals(s.hazardSent))&&wall>=s.sicknessSendAt)sendSickness(s,false);
        if(sessions.get(s.address)!=s)return;
        for(var entry:damage.entrySet()){if(s.hp<=0)break;damage(null,DeathSource.sickness(entry.getKey()).after(s.bittenBy),s,entry.getValue(),null,null,new double[3],false);sicknessHits++;}
    }
    private CharacterLocations.StateSave savePlayerState(Session s){
        UUID id=character(s);var state=playerState(s);
        if(locations.position(id)==null)locations.observe(id,point(s.pos));
        if(s.stateSave==null||s.stateSave.isDone()||!state.equals(s.lastStateRequest)){s.stateSave=locations.requestState(id,state);s.lastStateRequest=state;}
        return s.stateSave;
    }
    private void advancePlayerStates(){
        locations.advanceStateWrites();
        for(Session s:new ArrayList<>(sessions.values())){
            if(s.stateSave!=null&&s.stateSave.isDone()){
                try{s.stateSave.join();}catch(CompletionException error){if(!closed)remove(s);continue;}
            }
            if(s.vitalsQueued&&s.ready&&!s.respawning){
                s.vitalsQueued=false;
                enqueueOrRetire(s,GamePackets.vitals(tick,0,s.hp,s.maxHp,s.animation.aiming()));
                for(Session other:new ArrayList<>(sessions.values()))if(other!=s&&other.ready)
                    enqueueOrRetire(other,GamePackets.vitals(tick,s.entity,s.hp,s.maxHp,s.animation.aiming()));
            }
        }
    }
    private void vitals(Session s){if(s.ready&&s.pos!=null){s.vitalsQueued=true;savePlayerState(s);}}
    private void queueQuick(Session s,QuickIntent intent){
        if(!s.ready||s.hp<=0||s.knock.down()||s.respawning||s.quickIntents.size()>=32){if(s.ready)enqueue(s,0,inventories.quickSlotsFrame(character(s)));return;}s.quickIntents.addLast(intent);
    }
    private void advanceQuickSlots(){
        for(Session s:new ArrayList<>(sessions.values())){if(!s.ready||s.quickPending||s.quickIntents.isEmpty()||inventories.busy(character(s)))continue;QuickIntent intent=s.quickIntents.removeFirst();if(s.hp<=0||s.respawning){s.quickIntents.clear();continue;}UUID player=character(s);s.quickPending=true;
            java.util.function.Consumer<String> failed=error->{s.quickPending=false;if(sessions.get(s.address)==s&&s.ready){enqueue(s,0,inventories.quickSlotsFrame(player));enqueue(s,0,GamePackets.chat(error));}};
            if(intent.binding()!=null){var request=intent.binding();ItemStack current=request.source()==null?null:inventory(s).at(request.source()),expected=intent.source();if(request.source()!=null&&(current==null||expected==null||current.id()!=expected.id()||current.metadata()!=expected.metadata()||!Arrays.equals(current.state(),expected.state())||!Arrays.equals(current.properties(),expected.properties()))){failed.accept("quick_binding_source_changed");continue;}
                inventories.bindQuickSlot(player,request,plan->{s.quickPending=false;if(sessions.get(s.address)==s&&s.ready)enqueue(s,0,inventories.quickSlotsFrame(player));},failed);
            }else inventories.selectQuickSlot(player,intent.use(),address->{s.quickPending=false;if(sessions.get(s.address)!=s||!s.ready)return;if(address==null){failed.accept("quick_slot_item_missing");return;}useInventoryItem(s,address,()->{});},failed);
        }
    }
    /** Both the stock use button and the C wheel enter this existing authoritative item-use path. */
    private void useInventoryItem(Session s,Inventory.Address address,Runnable finished){
        ItemStack selected=address==null?null:inventory(s).at(address);if(selected!=null&&inventories.lootboxes().isBox(selected.id())){lootboxPreview(s,selected.id());finished.run();}
        else if(selected!=null&&economy!=null&&economy.commands(selected.id())!=null)useCommandItem(s,selected,finished);
        else if(selected!=null&&economy!=null&&economy.token(selected.id())!=null)useToken(s,selected,finished);
        else if(selected!=null&&ArmourPlates.plate(inventories.catalog().get(selected.id()).properties()))finished.run(); // a quick slot sends its own request as well
        else if(selected!=null&&selected.id()==CarriedLoot.PACK)unpack(s,address,finished);
        else medicine(s,address,finished);
    }
    private void unpack(Session s,Inventory.Address at,Runnable finished){
        inventories.edit(character(s),(mine,items)->CarriedLoot.unpacked(mine,items,at,s.grant.name()),plan->inventoryChanged(s,plan,()->{syncQuests(s,false);finished.run();}),why->{
            enqueue(s,0,GamePackets.chat(switch(why){case "not_the_owner"->"Этот рюкзак может распаковать только его владелец.";case "inventory_full"->"В рюкзаке нет места.";default->"Не удалось распаковать ("+why+").";}));finished.run();
        });
    }
    /** The whole stack goes into the wallet. */
    private void useToken(Session s,ItemStack item,Runnable finished){
        UUID ch=character(s);var token=economy.token(item.id());long amount=Math.multiplyExact(token.amount(),(long)item.count());boolean money=token.currency().equals("money");
        inventories.trade(ch,(inv,items)->TradePlans.remove(inv,Map.of(item.id(),item.count()),i->true),market,()->{
            if(money)economy.earn(ch,amount);else economy.earnCurrency(ch,token.currency(),amount);
        },plan->{
            market.confirm(()->{if(sessions.get(s.address)==s){if(!money)pushCurrency(s,ch,token.currency());enqueue(s,0,NativeSocialPackets.currencyEarned(token.currency(),amount));}});
            inventoryChanged(s,plan,finished);
        },error->{enqueue(s,0,GamePackets.chat("Не удалось использовать предмет: "+error));finished.run();});
    }
    /** Config "commands" of command items: "gif @p id count [meta]" gives items; "backend add-db-currency @l <cur> <n>"
     * and "tppoints add @p <n>" credit a local wallet. One unit is consumed first. */
    private record CommandEffect(int give,int count,int metadata,String currency,long amount){}
    private static String currencyLabel(String currency){return switch(currency){case "stalcoins"->"Сталкоины";case "sleeves"->"Багровые гильзы";case "snowflake_27"->"Снежинки";case "ny27-reward-token"->"Угольки";case "tppoints"->"РАП (Рубли Ассоциации Проводников)";default->currency;};}
    private void useCommandItem(Session s,ItemStack item,Runnable finished){
        UUID ch=character(s);List<CommandEffect> effects=new ArrayList<>();
        for(String command:economy.commands(item.id())){
            String[] w=command.trim().split("\\s+");
            try{
                if(w.length>=4&&w[0].equals("gif")&&w[1].equals("@p"))effects.add(new CommandEffect(Integer.parseInt(w[2]),Integer.parseInt(w[3]),w.length>=5?Integer.parseInt(w[4]):0,null,0));
                else if(w.length==5&&w[0].equals("backend")&&w[1].equals("add-db-currency"))effects.add(new CommandEffect(0,0,0,w[3],Long.parseLong(w[4])));
                else if(w.length==4&&w[0].equals("tppoints")&&w[1].equals("add"))effects.add(new CommandEffect(0,0,0,"tppoints",Long.parseLong(w[3])));
                else{enqueue(s,0,GamePackets.chat("Этот предмет пока не работает офлайн ("+command+")."));finished.run();return;}
            }catch(NumberFormatException e){enqueue(s,0,GamePackets.chat("Некорректная команда предмета: "+command));finished.run();return;}
        }
        inventories.takeFactory(ch,item.id(),1,plan->inventoryChanged(s,plan,()->{commandItemsUsed++;runCommandEffects(s,ch,item.id(),effects,0,false,finished);}),
            error->{enqueue(s,0,GamePackets.chat("Не удалось использовать предмет: "+error));finished.run();});
    }
    private void runCommandEffects(Session s,UUID ch,int source,List<CommandEffect> effects,int index,boolean gave,Runnable finished){
        if(index>=effects.size()){finished.run();return;}
        CommandEffect e=effects.get(index);
        if(e.currency()!=null){
            long balance=economy.earnCurrency(ch,e.currency(),e.amount());
            enqueue(s,0,NativeSocialPackets.notification(new Notices.Notice(currencyLabel(e.currency()),"+"+e.amount()+". Баланс: "+balance,"gift",null,0),System.currentTimeMillis()));noticesSent++;
            enqueue(s,0,GamePackets.chat(currencyLabel(e.currency())+": +"+e.amount()+" (баланс "+balance+")"));
            runCommandEffects(s,ch,source,effects,index+1,gave,finished);return;
        }
        inventories.give(ch,e.give(),e.count(),e.metadata(),null,plan->inventoryChanged(s,plan,()->runCommandEffects(s,ch,source,effects,index+1,true,finished)),
            error->{
                if(!gave&&index==0)inventories.give(ch,source,1,plan->inventoryChanged(s,plan,()->{}),ignored->{});// nothing given: return the used item
                enqueue(s,0,GamePackets.chat("Не удалось выдать содержимое: "+error+(gave?"":" (предмет возвращён)")));finished.run();});
    }
    private long commandItemsUsed;
    /** Such an item is set up by the client itself, see placeBarricade. */
    private boolean placeable(ItemStack item){var type=inventories.catalog().get(item.id());return type!=null&&BarricadePlacementPackets.placementAsset(type.type(),type.properties())!=null;}
    private void medicine(Session s,Inventory.Address address){medicine(s,address,()->{});}
    private void healingHeard(Session s,Inventory.Address address){ItemStack item=inventory(s).at(address);var type=item==null?null:inventories.catalog().get(item.id());if(type!=null)heard(s,Footsteps.item(type.properties()),false);}
    private void medicine(Session s,Inventory.Address address,Runnable finished){
        UUID id=character(s);
        if(s.gameplayMode!=PlayerRules.Mode.STALKER||s.hp<=0||s.knock.down()||s.respawning||s.medicineUse!=null||inventories.busy(id)||vitalsPending(id)){enqueue(s,0,GamePackets.chat("medicine_not_available"));finished.run();return;}
        long now=System.currentTimeMillis();var selection=s.effects.selectAddress(inventory(s),address,medicines,now,m->inventories.medicineAllowed(m.id(),"default","OPEN_WORLD"));
        if(selection==null){ItemStack at=address==null?null:inventory(s).at(address);if(at!=null&&placeable(at)){finished.run();return;}enqueue(s,0,GamePackets.chat(at!=null&&!medicines.containsKey(at.id())?"Этот предмет нельзя использовать.":"Препарат недоступен или на перезарядке."));inventorySnapshot(s,s.inventoryScreen.storageOpen()?-1:0);finished.run();return;}
        if(selection.medicine().rules().useMillis()>0){s.medicineUse=new MedicineUse(s,selection.medicine(),selection.address(),inventory(s).at(selection.address()),System.nanoTime());healingHeard(s,selection.address());finished.run();return;}
        healingHeard(s,selection.address());
        try{commitMedicine(s,selection.medicine(),s.effects.use(selection.medicine(),medicines,now),selection.address(),inventory(s).at(selection.address()),finished,()->{});}catch(IllegalArgumentException|IllegalStateException error){enqueue(s,0,GamePackets.chat(error.getMessage()));inventorySnapshot(s,s.inventoryScreen.storageOpen()?-1:0);finished.run();}
    }
    /** Native client owns the animation. This owner advances its factory-authored phases and durable item/effect writes. */
    private void advanceMedicines(long now){
        for(Session s:new ArrayList<>(sessions.values())){MedicineUse use=s.medicineUse;if(use==null||!s.ready)continue;UUID id=character(s);if(vitalsPending(id)||inventories.busy(id))continue;
            if(s.hp<=0||s.respawning||s.deathGeneration!=use.death){s.medicineUse=null;continue;}
            var stages=use.medicine.rules().stages();long elapsed=Math.max(0,(now-use.started)/1_000_000);boolean cancel=s.gameplayMode!=PlayerRules.Mode.STALKER||s.knock.down()||s.handContainer!=use.hand;
            // Matches reviewed 1321132729.class/goto: fullness cancels an active use, never an invented shorter animation.
            if(use.charged&&stages.stopOnFullHealth()&&s.hp>=s.maxHp-.001f&&(!use.initiallyFull||elapsed>=stages.startMillis()))cancel=true;
            try{
                if(cancel){s.medicineUse=null;if(use.charged)commitMedicine(s,null,s.effects.transition(use.effect,null,medicines,System.currentTimeMillis()),null,null,()->{},()->{});continue;}
                if(!use.charged&&stages.activeMillis()>0&&elapsed>=stages.startMillis()){
                    var active=use.medicine.activeUse();var change=s.effects.use(active,medicines,System.currentTimeMillis());commitMedicine(s,active,change,use.address,use.original,()->{},()->{use.charged=true;use.effect=change.added()==null?0:change.added().id();});continue;
                }
                if(elapsed<use.medicine.rules().useMillis())continue;
                s.medicineUse=null;var change=use.charged?s.effects.transition(use.effect,use.medicine,medicines,System.currentTimeMillis()):s.effects.use(use.medicine,medicines,System.currentTimeMillis());commitMedicine(s,use.medicine,change,use.charged?null:use.address,use.charged?null:use.original,()->{},()->{});
            }catch(IllegalArgumentException|IllegalStateException error){s.medicineUse=null;enqueue(s,0,GamePackets.chat(error.getMessage()));inventorySnapshot(s,s.inventoryScreen.storageOpen()?-1:0);}
        }
    }
    private void commitMedicine(Session s,GameItems.Medicine medicine,CharacterEffects.Change change,Inventory.Address address,ItemStack original,Runnable finished,Runnable applied){
        UUID id=character(s);long medicineDeath=s.deathGeneration,now=System.currentTimeMillis();
        Map<String,Float> plannedStats=effectStats(s,change.after(),now);
        boolean suppressed=change.added()!=null&&change.after().suppressed(medicines,now).contains(change.added().id());
        float instant=medicine==null||suppressed?0:medicine.instant();
        float instantHealing=HealthRules.healing(plannedStats,instant);
        var expected=new CharacterLocations.PlayerState(s.yaw,s.pitch,HealthRules.instant(s.hp,plannedStats,instant),s.handContainer,s.holstered,s.damageWall,s.stamina,s.sickness,s.knock.liftedAt());
        VitalsReceipt receipt=new VitalsReceipt(inventory(s).revision()+1,expected);JsonObject progress=change.after().json();progress.add(VitalsReceipt.KEY,receipt.json());
        locations.holdVitals(id);VitalsTask task=new VitalsTask(id,s,finished);medicineCommits.put(id,task);
        inventories.mutate(id,before->{if(address!=null&&!original.equals(before.at(address)))throw new IllegalArgumentException("medicine_inventory_changed");Map<Inventory.Address,ItemStack> changes=new LinkedHashMap<>();if(address!=null)changes.put(address,original.count(original.count()-1));return before.replace(changes,address==null?0:1);},progress,plan->{
            if(!inventories.admissionAllowed(id)){s.hp=expected.health();publishVitals(task,receipt,playerState(s));return;}
            if(s.deathGeneration!=medicineDeath||s.hp<=0){clearDeathEffects(s);inventoryChanged(s,plan,()->{});completeVitals(task,medicineCommits);return;}
            var previous=s.effects.active(Long.MIN_VALUE);s.effects=CharacterEffects.read(inventories.gameplay(id),medicines,System.currentTimeMillis());refreshStats(s);s.hp=Math.min(s.maxHp,Math.max(0,s.hp+instantHealing));
            // The locations marker precedes later HP snapshots; startup can replay the inventory receipt.
            publishVitals(task,receipt,playerState(s));
            if(s.hp==0&&s.deathGeneration==medicineDeath&&sessions.get(s.address)==s)playerDeath(s,null,DeathSource.NATURAL,null,"",null,new double[3]);
            if(!closed&&sessions.get(s.address)==s){inventoryChanged(s,plan,()->{});var current=s.effects.active(Long.MIN_VALUE);Set<Integer> oldIds=new HashSet<>(),newIds=new HashSet<>();previous.forEach(e->oldIds.add(e.id()));current.forEach(e->newIds.add(e.id()));sendEffects(s,previous.stream().filter(e->!newIds.contains(e.id())).toList(),current.stream().filter(e->!oldIds.contains(e.id())).toList());vitals(s);}
            applied.run();
        },error->{completeVitals(task,medicineCommits);s.medicineUse=null;if(!closed&&sessions.get(s.address)==s){enqueue(s,0,GamePackets.chat(error));inventorySnapshot(s,s.inventoryScreen.storageOpen()?-1:0);}});
    }
    private void areaHealing(Session s,List<AreaExposure.Contact> contacts,long now){
        UUID id=character(s);if(s.hp<=0||s.knock.down()||s.respawning||s.teleport!=null||s.gameplayMode!=PlayerRules.Mode.STALKER||inventories.busy(id)||vitalsPending(id))return;
        for(var contact:contacts){var source=contact.activation();int profile=source.profiles().indexOf(contact.profile());if(contact.profile().heal()<=0||profile<0||inventories.areaApplied(id,source.projectile(),profile))continue;
            float healing=HealthRules.healing(s.stats,contact.profile().heal());long death=s.deathGeneration;
            var expected=new CharacterLocations.PlayerState(s.yaw,s.pitch,HealthRules.instant(s.hp,s.stats,contact.profile().heal()),s.handContainer,s.holstered,s.damageWall,s.stamina,s.sickness,s.knock.liftedAt());
            Set<UUID> active=new HashSet<>();for(var area:grenadeAreas.states())active.add(area.projectile());
            locations.holdVitals(id);VitalsTask task=new VitalsTask(id,s,()->{});areaHealCommits.put(id,task);
            inventories.healArea(id,source,profile,active,expected,result->{
                if(!result.applied()){completeVitals(task,areaHealCommits);return;}
                areaHealApplied++;
                if(s.deathGeneration!=death||s.hp<=0){clearDeathEffects(s);completeVitals(task,areaHealCommits);return;}
                s.hp=Math.min(s.maxHp,Math.max(0,s.hp+healing));publishVitals(task,result.receipt(),playerState(s));
                if(!closed&&sessions.get(s.address)==s){vitals(s);syncAmmo(s);}
            },error->{areaHealDenied++;completeVitals(task,areaHealCommits);if(!closed&&sessions.get(s.address)==s)enqueue(s,0,GamePackets.chat(error));});
            return;
        }
    }
    private boolean reviveValid(ReviveCheck check,long now){Session target=check.target();return target.ready&&target.hp==0&&!target.respawning&&target.teleport==null&&target.gameplayMode==PlayerRules.Mode.STALKER&&target.life==check.life()&&Objects.equals(target.grenadeDeath,check.death())&&Arrays.equals(target.pos,check.position())&&sessions.get(target.address)==target&&now<check.source().started()+check.source().profiles().get(check.profile()).durationMillis();}
    private void advanceRevives(long wall){
        for(var entry:new ArrayList<>(reviveChecks.entrySet())){var check=entry.getValue();UUID id=entry.getKey();Session target=check.target();if(!reviveValid(check,wall)){reviveChecks.remove(id,check);check.placement().cancel(false);continue;}if(!check.placement().isDone())continue;
            reviveChecks.remove(id,check);int placed;try{placed=check.placement().join();}catch(CompletionException error){if(error.getCause() instanceof RejectedExecutionException){target.reviveCheckAt=wall+100;continue;}reviveErrors++;target.reviveCheckAt=check.source().until();continue;}
            if(placed!=1){target.reviveCheckAt=placed==0?wall+100:check.source().started()+check.source().profiles().get(check.profile()).durationMillis();if(placed!=0)reviveDenied++;continue;}
            if(inventories.busy(id)||vitalsPending(id)){target.reviveCheckAt=wall+25;continue;}
            refreshStats(target);var expected=new CharacterLocations.PlayerState(target.yaw,target.pitch,target.maxHp,target.handContainer,target.holstered,0,target.maxStamina,target.sickness);locations.holdVitals(id);var task=new VitalsTask(id,target,()->{});reviveCommits.put(id,task);
            inventories.reviveArea(id,check.source(),check.profile(),check.death(),grenadeAreas.states().stream().map(GrenadeAreaStore.Activation::projectile).collect(java.util.stream.Collectors.toSet()),wall,expected,result->{
                if(!result.applied()){completeVitals(task,reviveCommits);return;}
                // Pending commit fences automatic respawn and a new ready session for this character.
                if(target.life!=check.life()||!Objects.equals(target.grenadeDeath,check.death())){reviveErrors++;completeVitals(task,reviveCommits);return;}
                target.hp=expected.health();target.stamina=expected.stamina();target.damageWall=0;target.lastDamage=0;target.deadUntil=0;target.grenadeDeath=null;target.life++;target.velocity=new double[3];target.motion.reset();target.posture.reset();target.animation.reset();target.mode=0;target.speed=0;target.ground=true;target.reloadAt=0;target.swing=null;revives++;publishVitals(task,result.receipt(),expected);
                corpseDespawn(corpses.retire(target.lastCorpse));target.lastCorpse=null;
                if(!closed&&sessions.get(target.address)==target){enqueue(target,0,Wire.concat(packets.respawn(target.pos),packets.ready(target.pos,++tick,target.yaw,target.pitch,movementConfiguration(target)),GamePackets.velocityReset()));loadout(target);sendPermissions(target,true);enqueue(target,0,GamePackets.attributes(++tick,0,playerRelations(target)));sendEffects(target,List.of(),target.effects.active(System.currentTimeMillis()));sendPulseEffects(target,List.of(),target.pulses.effects(System.currentTimeMillis()));sendSickness(target,true);resetPoses(target);vitals(target);}
            },error->{reviveDenied++;target.reviveCheckAt=check.source().until();completeVitals(task,reviveCommits);});
        }
        if(reviveChecks.size()>=32)return;
        for(Session target:List.copyOf(sessions.values())){UUID id=target.grant==null?null:character(target);if(id==null||!target.ready||target.hp!=0||target.grenadeDeath==null||target.respawning||target.teleport!=null||target.gameplayMode!=PlayerRules.Mode.STALKER||wall<target.reviveCheckAt||inventories.busy(id)||vitalsPending(id))continue;
            sourceLoop: for(var source:grenadeAreas.states())if(source.reviveTargets()!=null&&Objects.equals(source.reviveTargets().get(id),target.grenadeDeath))for(int profile=0;profile<source.profiles().size();profile++)if(GrenadeAreaComponents.revive(List.of(source.profiles().get(profile)))&&wall<source.started()+source.profiles().get(profile).durationMillis()&&!inventories.areaApplied(id,source.projectile(),profile)){
                if(reviveChecks.size()>=32)return;double[] at=target.pos.clone();reviveChecks.put(id,new ReviveCheck(target,source,profile,target.grenadeDeath,target.life,at,world.submit(owner->owner.nativePlacement(point(at)))));break sourceLoop;
            }
        }
    }
    private void applyPulseEffects(Session s,long wall){
        UUID id=character(s);if(s.hp<=0||s.respawning||s.teleport!=null||s.gameplayMode!=PlayerRules.Mode.STALKER||inventories.busy(id)||vitalsPending(id))return;
        for(var source:grenadeAreas.states())if(source.pulseTargets()!=null&&source.pulseTargets().contains(id)&&wall<source.until()&&GrenadeAreaScenes.pulse(source.profiles())&&!s.pulses.retired(source.projectile())&&!inventories.areaApplied(id,source.projectile(),0)){
            var scope=pulseScope(id);var preview=s.pulses.apply(source,0,scope.live(),wall);var beforePulses=s.pulses;s.pulses=preview;var stats=effectStats(s,s.effects,wall);s.pulses=beforePulses;long death=s.deathGeneration;var expected=new CharacterLocations.PlayerState(s.yaw,s.pitch,Math.min(s.hp,HealthRules.maximum(stats)),s.handContainer,s.holstered,s.damageWall,Math.min(s.stamina,staminaRules.capacity(stats)),s.sickness);locations.holdVitals(id);var task=new VitalsTask(id,s,()->{});pulseCommits.put(id,task);
            inventories.applyPulse(id,source,0,scope.live(),wall,expected,result->{
                if(!result.applied()){completeVitals(task,pulseCommits);return;}pulseApplied++;
                if(s.deathGeneration!=death||s.hp<=0){clearDeathEffects(s);completeVitals(task,pulseCommits);return;}
                var old=s.pulses.effects(Long.MIN_VALUE);s.pulses=result.after().expire(System.currentTimeMillis());refreshStats(s);publishVitals(task,result.receipt(),playerState(s));
                if(!closed&&sessions.get(s.address)==s){Set<Integer> previous=new HashSet<>(),current=new HashSet<>();old.forEach(e->previous.add(e.id()));var added=s.pulses.effects(System.currentTimeMillis());added.forEach(e->current.add(e.id()));sendPulseEffects(s,old.stream().filter(e->!current.contains(e.id())).toList(),added.stream().filter(e->!previous.contains(e.id())).toList());vitals(s);syncAmmo(s);}
            },error->{pulseDenied++;completeVitals(task,pulseCommits);if(!closed&&sessions.get(s.address)==s)enqueue(s,0,GamePackets.chat(error));});return;
        }
    }
    private void effectTick(Session s,long now){
        long wall=System.currentTimeMillis();var expired=s.effects.expire(wall);if(!expired.removed().isEmpty()){s.effects=expired.after();s.effectsExpireBefore=Math.max(s.effectsExpireBefore,wall);refreshStats(s);sendEffects(s,expired.removed(),List.of());vitals(s);}
        if(s.effectsExpireBefore!=0&&inventories.expireEffects(character(s),s.effectsExpireBefore))s.effectsExpireBefore=0;
        var pulseBefore=s.pulses.effects(Long.MIN_VALUE);var pulseAfter=s.pulses.expire(wall);if(pulseAfter.active(Long.MIN_VALUE).size()!=pulseBefore.size()){Set<Integer> held=new HashSet<>();pulseAfter.effects(Long.MIN_VALUE).forEach(e->held.add(e.id()));s.pulses=pulseAfter;s.effectsExpireBefore=Math.max(s.effectsExpireBefore,wall);refreshStats(s);sendPulseEffects(s,pulseBefore.stream().filter(e->!held.contains(e.id())).toList(),List.of());vitals(s);}
        if(s.hp<=0)return;applyPulseEffects(s,wall);if(s.reactions.ended(wall)){refreshStats(s);vitals(s);}advanceSickness(s,wall);if(s.hp<=0)return;float before=s.hp;
        if(!s.knock.down())s.hp=healthRules.step(s.hp,s.maxHp,s.stats,(now-s.lastDamage)/1e9,.05);
        if(s.hp==0){playerDeath(s,null,DeathSource.ARTEFACT,null,"",null,new double[3]);vitals(s);}
        else if(s.hp!=before){savePlayerState(s);s.vitalsDue=true;}
        if(s.vitalsDue&&now-s.lastVitals>=200_000_000){s.lastVitals=now;s.vitalsDue=false;vitals(s);}
    }
    private void staminaTick(Session s,long now){
        if(s.hp<=0)return;float before=s.stamina;if(s.gameplayMode==PlayerRules.Mode.ADMIN)s.stamina=s.maxStamina;else s.stamina=staminaRules.step(s.stamina,s.maxStamina,now-s.lastInput>=500_000_000?0:s.mode,s.stats,.05,s.overload.drain);if(!s.overload.mayRun()&&s.mode==5&&s.gameplayMode!=PlayerRules.Mode.ADMIN)s.stamina=0;
        if(s.stamina!=before)savePlayerState(s);
        if(s.reportedStamina!=null&&now-s.lastStaminaCorrection>=500_000_000){
            // The client also pays for jumps, standing up and holding the breath, so a lower value is right.
            if(s.gameplayMode!=PlayerRules.Mode.ADMIN&&s.reportedStamina>=0&&s.stamina-s.reportedStamina>.08f)s.stamina=s.reportedStamina;
            if(Math.abs(s.stamina-s.reportedStamina)>.08f)enqueue(s,0,Wire.dynamic("1455734411",Wire.bytes(o->o.writeFloat(staminaRules.correction(s.stamina,s.reportedStamina,s.maxStamina)))));
            s.reportedStamina=null;s.lastStaminaCorrection=now;
        }
    }
    private static Inventory.Address nullableAddress(DataInputStream in)throws IOException{int present=in.readUnsignedByte();if(present>1)throw new IOException("inventory_presence");return present==0?null:new Inventory.Address(in.readUnsignedByte(),in.readUnsignedByte(),in.readUnsignedShort());}
    private Inventory inventory(Session s){return inventories.inventory(character(s));}
    private Map<Integer,byte[]> equipment(Session s){Map<Integer,byte[]> attributes=new TreeMap<>();for(int container=0;container<12;container++){ItemStack stack=inventory(s).at(new Inventory.Address(0,container,0));if(stack==null)attributes.put(55+container,null);else{byte[] appearance=inventories.appearance(character(s),container);if(appearance==null)throw new IllegalArgumentException("equipment_appearance_missing:"+stack.id());appearance=appearance.clone();int mask=stack.equipmentMask();appearance[4]=(byte)((mask&(1<<8))!=0?1:0);appearance[5]=(byte)((mask&(1<<9))!=0?1:0);appearance[6]=(byte)((mask&(1<<11))!=0?1:0);attributes.put(55+container,appearance);}}return attributes;}
    private boolean openInventory(Session s){
        if(!InventoryScreen.available(s.hp,s.respawning))return false;
        enqueue(s,0,InventoryScreen.player(inventory(s),GamePackets.attributes(tick,0,equipment(s))));return true;
    }
    private boolean openStorage(Session s,int page,boolean refreshPlayer){
        var plan=s.inventoryScreen.prepare(page,refreshPlayer);if(!InventoryScreen.available(s.hp,s.respawning))return false;
        var root=inventory(s);byte[] attributes=plan.refreshPlayer()?GamePackets.attributes(tick,0,equipment(s)):new byte[0];
        enqueue(s,0,InventoryScreen.storage(root,plan,attributes));s.inventoryScreen.opened(plan);return true;
    }
    /** The bin: items deleted during the last week. */
    private void openTrash(Session s){
        if(!InventoryScreen.available(s.hp,s.respawning))return;
        if(!s.inBase){messageBox(s,"trash_storage_not_available");return;}
        long now=System.currentTimeMillis();
        Runnable show=()->{
            if(closed||sessions.get(s.address)!=s)return;
            if(!s.inventoryScreen.storageOpen())openInventory(s);
            enqueue(s,0,Wire.concat(Wire.dynamic(MailPackets.OPEN_TRASH,MailPackets.window(-1)),InventoryPackets.snapshot(inventory(s),-1,0,StorageLayout.TRASH)));s.inventoryScreen.trashOpened();
        };
        if(inventory(s).expired(now).isEmpty())show.run();else inventories.mutateAsync(character(s),before->before.replace(before.expired(now),0),plan->show.run(),error->show.run());
    }
    private void inventorySnapshot(Session s,int owner){if(owner==0)enqueue(s,0,InventoryPackets.snapshot(inventory(s),0,0,0));else enqueue(s,0,InventoryPackets.snapshot(inventory(s),-1,0,s.inventoryScreen.page()));enqueue(s,0,InventoryPackets.snapshot(inventory(s),owner,1,0));}
    private void refreshWeapon(Session s,Runnable ready){if(sessions.get(s.address)!=s)return;cancelUnjam(s);long inventoryRevision=inventory(s).revision();cancelLauncherReload(s);inventories.weapon(character(s),s.handContainer,weapon->{if(sessions.get(s.address)!=s)return;if(s.ready&&inventory(s).revision()!=inventoryRevision)inventorySnapshot(s,0);refreshStats(s);s.baseWeapon=weapon;s.weapon=tunedWeapon(weapon);s.rounds=weapon==null?0:weapon.rounds();s.firearm=weapon==null?inventories.identity(character(s),s.handContainer):weapon.identity();s.reloadAt=0;s.animation.cancel();s.physicalCycle=weapon==null?null:PhysicalReload.activeSaved(inventories.gameplay(character(s)),s.firearm);refreshReserve(s);ready.run();},error->{enqueue(s,0,GamePackets.chat(error));remove(s);});}
    static int carriedAmmo(Map<Inventory.Address,ItemStack> items, java.util.function.IntPredicate matches){
        return items.entrySet().stream()
            .filter(entry->entry.getKey().aggregate()==1&&matches.test(entry.getValue().id()))
            .mapToInt(entry->entry.getValue().count()).sum();
    }
    private void refreshReserve(Session s){
        s.reserve=s.weapon==null?0:carriedAmmo(inventory(s).items(),s.weapon.profile().ammunition()::contains);
    }
    private void syncHand(Session s){
        var attributes=hand(s);
        enqueue(s,0,GamePackets.attributes(tick,0,attributes));
        if(s.ready){
            byte[] remote=GamePackets.attributes(tick,s.entity,remoteHand(s));
            for(Session viewer:sessions.values())if(viewer!=s&&viewer.ready)enqueue(viewer,0,remote);
        }
    }
    private void syncRemoteEquipment(Session s){
        if(!s.ready)return;
        byte[] remote=Wire.concat(GamePackets.attributes(tick,s.entity,equipment(s)),
                GamePackets.attributes(tick,s.entity,remoteHand(s)));
        for(Session viewer:sessions.values())if(viewer!=s&&viewer.ready)enqueue(viewer,0,remote);
    }
    private void visualHand(Session s,int container,long deadline){
        s.visualHand=container;
        s.visualHandUntil=deadline;
        byte[] update=GamePackets.attributes(tick,s.entity,remoteHand(s));
        for(Session viewer:sessions.values())if(viewer!=s&&viewer.ready)enqueue(viewer,0,update);
    }
    private void advanceVisualHand(Session s,long now){
        if(s.visualHand==-1||now<s.visualHandUntil)return;
        if(s.grenadeUse.held()!=null&&s.visualHand==HandPackets.GRENADE)return;
        s.visualHand=-1;
        syncRemoteEquipment(s);
    }
    private void weaponVisualAction(Session s,int item,PlayerAnimationPackets.Action action){
        if(action==PlayerAnimationPackets.Action.THROW_PREPARE)s.animation.prepareThrow();else if(action==PlayerAnimationPackets.Action.THROW_FINISH)s.animation.finishThrow();
        byte[] frame=PlayerAnimationPackets.action(s.entity,item,action);
        for(Session viewer:sessions.values())if(viewer!=s&&viewer.ready&&viewer.weaponActionEvents&&distance(viewer.pos,s.pos)<=128)
            enqueue(viewer,0,frame);
    }
    private void syncLoadoutHand(Session s){
        // The inventory change can reconstruct the equipped weapon on the client.
        // Apply the hand selector after that update and the owner counter after both.
        byte[] stack=weaponInventoryPoint(s);
        if(stack.length!=0)enqueue(s,0,stack);
        syncHand(s);
        syncAmmoCounter(s);
    }
    private void inventoryChanged(Session s,Inventory.Plan plan,Runnable done){
        if(closed||sessions.get(s.address)!=s){done.run();return;}
        for(var e:plan.changes().entrySet()){Inventory.Address a=e.getKey();if(a.aggregate()<2)enqueue(s,0,InventoryPackets.point(0,-1,a,e.getValue()));if(s.inventoryScreen.storageOpen()&&(a.aggregate()==1||a.aggregate()==2&&a.container()==s.inventoryScreen.page()))enqueue(s,0,InventoryPackets.point(-1,-1,a,e.getValue()));}
        boolean lostOverride=s.handOverride!=null&&inventory(s).at(s.handOverride.address())!=s.handOverride.item();
        if(lostOverride){ // the same detector with another charge stays in the hands
            var now=inventory(s).at(s.handOverride.address());boolean same=now!=null&&now.id()==s.handOverride.item().id()&&plan.changes().size()==1;
            s.handOverride=same?new HandPackets.HeldOverride(s.handOverride.address(),s.handOverride.identity(),now):null;
        }
        if(s.scanner!=null){
            var now=inventory(s).at(s.scanner.address());if(now!=s.scanner.item()){
                boolean same=now!=null&&now.id()==s.scanner.item().id()&&plan.changes().size()==1;s.scanner=same?new HandPackets.HeldOverride(s.scanner.address(),s.scanner.identity(),now):null;
                if(!same&&s.scannerOut){s.scannerOut=false;lostOverride=true;}
            }
        }
        if(plan.changes().keySet().stream().anyMatch(a->a.aggregate()==0)){
            // A different instance of the same model can occupy the same slot.
            if(plan.changes().entrySet().stream().anyMatch(e->e.getKey().aggregate()==0&&e.getValue()!=null&&e.getValue().stateful()))s.wornChanged=true;
            refreshWeapon(s,()->{
                enqueue(s,0,GamePackets.attributes(tick,0,equipment(s)));
                inventorySnapshot(s,0);
                for(Session viewer:sessions.values())if(viewer!=s&&viewer.ready)enqueue(viewer,0,Wire.concat(
                        GamePackets.attributes(tick,s.entity,equipment(s)),
                        GamePackets.attributes(tick,s.entity,playerRelations(s))));
                syncLoadoutHand(s);
                vitals(s);
                done.run();
            });
        }else{
            refreshReserve(s);
            if(lostOverride)syncLoadoutHand(s);
            done.run();
        }
    }
    private void inventorySort(Session s,byte[] body)throws Exception{
        Inventory.Address target=InventoryPackets.sort(body,s.inventoryScreen.page(),s.inventoryScreen.storageOpen());boolean storage=target.aggregate()==2;
        if(storage&&(!s.inventoryScreen.storageOpen()||target.container()!=s.inventoryScreen.page())){inventorySnapshot(s,-1);return;}
        if(!InventoryScreen.available(s.hp,s.respawning)){inventorySnapshot(s,storage?-1:0);return;}
        inventories.sort(character(s),target,plan->{
            if(closed||sessions.get(s.address)!=s||storage&&!s.inventoryScreen.storageOpen())return;
            if(plan.changes().size()>32)inventorySnapshot(s,storage?-1:0);else inventoryChanged(s,plan,()->{});
        },error->{if(!closed&&sessions.get(s.address)==s&&(!storage||s.inventoryScreen.storageOpen()))inventorySnapshot(s,storage?-1:0);});
    }
    private void rejectInventoryTransfers(Session s,List<InventoryTransferQueue.Entry<InventoryTransfer>> batch){
        if(closed||sessions.get(s.address)!=s)return;
        Set<Integer> owners=new LinkedHashSet<>();for(var entry:batch)owners.add(entry.value().request().owner());
        for(int owner:owners)inventorySnapshot(s,owner);for(var entry:batch){var request=entry.value().request();enqueue(s,0,InventoryPackets.ack(request.owner(),request.sequence()));}
    }
    private boolean itemActionVisible(Session s,int owner,Inventory.Address target,Inventory.Address source){
        return InventoryScreen.available(s.hp,s.respawning)&&s.inventoryScreen.visible(owner,target)
            &&(source==null||s.inventoryScreen.visible(owner,source));
    }
    private void rejectItemAction(Session s,int owner,int sequence){
        if(owner==0||owner==-1){inventorySnapshot(s,owner);enqueue(s,0,InventoryPackets.ack(owner,sequence));}
    }
    private boolean validInventoryTransfer(Session s,InventoryTransfer transfer){
        var request=transfer.request();int owner=request.owner();
        return InventoryScreen.available(s.hp,s.respawning)&&(owner!=-1||transfer.page()==s.inventoryScreen.page())
            &&(s.inventoryScreen.visible(owner,request.source())||!request.destinations().isEmpty()&&s.inventoryScreen.restores(owner,request.source()))&&request.destinations().stream().allMatch(a->s.inventoryScreen.visible(owner,a));
    }
    private static Inventory.Plan transferPlan(Inventory before,InventoryTransfer transfer){
        var request=transfer.request();if(request.destinations().isEmpty())throw new IllegalArgumentException("drop_not_available");
        if(transfer.packet()==2009){
            if(request.targetAggregate()<0||request.targetAggregate()>1||(request.source().aggregate()==2?0:request.source().aggregate())==request.targetAggregate())throw new IllegalArgumentException("quick_aggregate");
            for(Inventory.Address address:request.destinations())if((address.aggregate()==2?0:address.aggregate())!=request.targetAggregate())throw new IllegalArgumentException("quick_aggregate");
            return before.quick(request.source(),request.destinations(),request.count());
        }return before.move(request.source(),request.destinations().get(0),request.count(),request.split());
    }
    private void advanceInventoryTransfers(Session s,long now){
        if(closed||sessions.get(s.address)!=s){inventoryTransfers.discard(s);return;}
        if(!s.ready||inventories.busy(character(s))||vitalsPending(character(s)))return;
        var batch=inventoryTransfers.start(s,64);if(batch.isEmpty())return;
        Runnable rejected=()->{List<InventoryTransferQueue.Entry<InventoryTransfer>> all=new ArrayList<>(batch);all.addAll(inventoryTransfers.cancelWaiting(s));inventoryTransfers.complete(s,batch);rejectInventoryTransfers(s,all);};
        if(batch.stream().anyMatch(entry->now-entry.at()>15_000_000_000L||!validInventoryTransfer(s,entry.value()))){rejected.run();return;}
        // Native bulk actions send several predicted requests in one frame. Publish one final journal revision.
        inventories.mutateAsync(character(s),before->{Inventory working=before;Map<Inventory.Address,ItemStack> changes=new LinkedHashMap<>();int moved=0;
            for(var entry:batch){var step=transferPlan(working,entry.value());inventories.validateEquipmentTransfer(step);working=step.after();changes.putAll(step.changes());moved=Math.addExact(moved,step.moved());}
            return before.replace(changes,moved);
        },plan->{
            if(closed||sessions.get(s.address)!=s){inventoryTransfers.discard(s);return;}
            Runnable done=()->{if(!closed&&sessions.get(s.address)==s)for(var entry:batch){var request=entry.value().request();enqueue(s,0,InventoryPackets.ack(request.owner(),request.sequence()));}inventoryTransfers.complete(s,batch);};
            if(plan.changes().size()>32&&plan.changes().keySet().stream().noneMatch(a->a.aggregate()==0)){inventorySnapshot(s,0);if(s.inventoryScreen.storageOpen())inventorySnapshot(s,-1);refreshReserve(s);done.run();}
            else inventoryChanged(s,plan,done);
        },error->rejected.run());
    }
    private void inventoryDelete(Session s,byte[] body)throws Exception{
        var request=InventoryPackets.delete(body);int owner=request.owner(),sequence=request.sequence();Inventory.Address address=request.address();Runnable ack=()->enqueue(s,0,InventoryPackets.ack(owner,sequence));
        if(owner==-1){if(!s.inventoryScreen.storageOpen()){inventorySnapshot(s,-1);ack.run();return;}if(address.aggregate()==0&&address.container()==0)address=new Inventory.Address(2,s.inventoryScreen.page(),address.slot());}
        if(owner!=0&&owner!=-1||!StorageLayout.validAddress(address)){inventorySnapshot(s,owner==-1?-1:0);ack.run();return;}
        inventories.delete(character(s),address,plan->inventoryChanged(s,plan,ack),error->{inventorySnapshot(s,owner==-1?-1:0);ack.run();if(error.equals("trash_storage_full")||error.equals("item_delete_blocked"))messageBox(s,error);else enqueue(s,0,GamePackets.chat(error));});
    }
    private void inventoryRequest(Session s,int id,byte[] body)throws Exception{
        vendorCartReturn(s);barterCartReturn(s); // window closed without 1570
        if(id==1627){var request=inventories.itemSlotRequest(true,body);Inventory.Address source=request.source();Runnable ack=()->enqueue(s,0,InventoryPackets.ack(request.owner(),request.sequence()));
            if(request.owner()!=0||request.target()==null||!StorageLayout.validAddress(request.target())||request.target().aggregate()==2||source!=null&&(!StorageLayout.validAddress(source)||source.aggregate()!=1||source.equals(request.target()))){inventorySnapshot(s,0);ack.run();return;}
            inventories.bolt(character(s),request.target(),source,plan->inventoryChanged(s,plan,ack),error->{inventorySnapshot(s,0);ack.run();enqueue(s,0,GamePackets.chat(error));});return;}

        var request=InventoryPackets.read(id,body,s.inventoryScreen.page());var transfer=new InventoryTransfer(id,request,s.inventoryScreen.page());
        var entry=new InventoryTransferQueue.Entry<>(transfer,null,1,System.nanoTime());
        if(!validInventoryTransfer(s,transfer)){rejectInventoryTransfers(s,List.of(entry));return;}
        // A full destination produces a stock quick packet with no changed cells. It still needs its ACK.
        if(id==2009&&request.destinations().isEmpty()){
            if(!StorageLayout.validAddress(request.source())||request.targetAggregate()<0||request.targetAggregate()>1||(request.source().aggregate()==2?0:request.source().aggregate())==request.targetAggregate()){rejectInventoryTransfers(s,List.of(entry));return;}
            enqueue(s,0,InventoryPackets.ack(request.owner(),request.sequence()));return;
        }
        Object key=request.sequence()<0?null:request.owner()+":"+request.sequence();int bytes=96+body.length+24*request.destinations().size();
        var admission=inventoryTransfers.offer(s,transfer,key,bytes,entry.at());
        if(admission==InventoryTransferQueue.Admission.FULL){rejectInventoryTransfers(s,List.of(entry));return;}
        if(admission==InventoryTransferQueue.Admission.ACCEPTED)advanceInventoryTransfers(s,entry.at());
    }
    private double[] configuredSpawn(Session s){return regions==null?new double[]{spawn[0]+(s.entity-2)*5,spawn[1],spawn[2]}:spawn.clone();}
    private double[] spawn(Session s){return vector(locations.spawn(character(s),point(configuredSpawn(s))));}
    private static World.Vec point(double[] p){return new World.Vec(p[0],p[1],p[2]);}
    private static double[] vector(World.Vec p){return new double[]{p.x(),p.y(),p.z()};}
    private double[][] placementCandidates(Session s,boolean restore){LinkedHashSet<World.Vec> values=new LinkedHashSet<>();World.Vec saved=restore?locations.position(character(s)):null;if(saved!=null)values.add(saved);values.addAll(locations.spawnCandidates(character(s),point(configuredSpawn(s))));return values.stream().map(GameServer::vector).toArray(double[][]::new);}
    private void beginPlacement(Session s,double[][] candidates){s.candidates=candidates;s.candidate=0;s.positioned=false;s.placement=null;s.placementDeadline=System.nanoTime()+3_000_000_000L;s.nextPlacement=0;}
    private void restoreJoinState(Session s){s.knock=new Knockdown(knockRules);s.configuredScale=inventories.scale(character(s)).factor();s.characterScale=1;s.grenadeDeath=CharacterRevival.read(inventories.gameplay(character(s))).filter(CharacterRevival::active).map(CharacterRevival::death).orElse(null);s.pulses=inventories.pulseEffects(character(s),System.currentTimeMillis());s.effects=CharacterEffects.read(inventories.gameplay(character(s)),medicines,System.currentTimeMillis());refreshStats(s);s.restoredState=locations.state(character(s));if(s.restoredState!=null){s.knock.restoreCooldown(s.restoredState.liftedAt(),System.currentTimeMillis());s.sickness=s.restoredState.sickness().restored(sicknessRules,System.currentTimeMillis());s.selectedAreas=s.gameplayMode==PlayerRules.Mode.STALKER&&s.restoredState.health()>0?AreaExposure.select(grenadeAreaScenes.contacts(grenadeAreas.states(),s.pos,CharacterScale.height(s.posture.locomotion(),s.characterScale),System.currentTimeMillis()),areaRelations,areaActor(s),this::liveAreaOwner,AreaRelations.Mode.DEFAULT):List.of();s.sicknessExposure=inventories.medicineStats(s.selectedAreas.stream().map(c->c.profile().stats()).toList());refreshStats(s);s.hp=Math.min(s.maxHp,s.restoredState.health());s.stamina=Math.min(s.maxStamina,s.restoredState.stamina());s.observedStamina=s.stamina;s.restoredState=null;}}
    private void completeJoin(Session s){if(sessions.get(s.address)==s&&!s.ready&&s.inventoryReady&&s.positioned&&!vitalsPending(character(s))&&!locations.stateSavePending(character(s))){
            if(s.joinVitals==null){UUID id=character(s);var receipt=VitalsReceipt.read(inventories.gameplay(id),inventories.inventory(id).revision());s.joinVitals=locations.recoverVitalsAt(id,receipt,point(s.pos));}
            if(!s.joinVitals.isDone())return;
            try{s.joinVitals.join();}catch(CompletionException error){System.err.println("Join vitals recovery failed: "+error.getCause());remove(s);return;}
            restoreJoinState(s);join(s,s.loginProtocol);if(s.knock.liftedAt()!=0)knockState(s);if(s.hp==0){if(s.grenadeDeath==null)s.grenadeDeath=UUID.randomUUID();s.deadUntil=System.nanoTime()+CorpseLifecycle.RESPAWN_NANOS;s.deathReport=DeathSource.Report.restore(inventories.gameplay(character(s)),s.grenadeDeath);clearDeathEffects(s);enqueue(s,0,Wire.concat(s.deathReport.packet(s.grant.name(),s.pos),GamePackets.respawnOptions()));}}}
    private void advanceRespawnState(Session s){
        if(s.respawnStateSave==null||!s.respawnStateSave.isDone())return;
        try{s.respawnStateSave.join();}catch(CompletionException failure){s.respawnStateSave=null;remove(s);return;}
        s.respawnStateSave=null;
        s.respawning=false;s.deadUntil=0;s.velocity=new double[3];s.motion.reset();respawns++;s.worldItemsSeen.clear();if(loot!=null)loot.forgetBags(s);s.measured=null;s.nextWeigh=0;s.lastMovementConfigurationSent=null;s.exportView.clear();s.chunks.clear();s.voids.clear();s.chunkRevisions.clear();s.chunkShownAt.clear();s.cachedRequests.clear();s.deliveries.clear();s.faults.clear();s.manifestRetryAt=0;s.deltas=null;s.completeTiles=null;s.completeTileAt=0;s.pendingChunks.clear();s.chunkX=Integer.MIN_VALUE;s.window.reset();s.windowEpoch++;enqueue(s,0,packets.respawn(s.pos));enqueue(s,0,scaledReady(s));loadout(s);sendPermissions(s,true);enqueue(s,0,GamePackets.attributes(++tick,0,playerRelations(s)));enqueue(s,0,moneyAttribute(economy.balance(character(s))));syncQuests(s,true);for(Session other:sessions.values())if(other!=s&&other.ready)enqueue(other,0,GamePackets.vitals(tick,s.entity,s.hp,s.maxHp,s.animation.aiming()));
    }
    private void advancePlacement(Session s,long now){
        if(s.candidates==null)return;
        if(s.placement!=null){if(!s.placement.isDone())return;int result;try{result=s.placement.join();}catch(Exception failure){result=failure.getCause() instanceof RejectedExecutionException?0:2;}s.placement=null;
            if(result==1){s.pos=s.candidates[s.candidate];s.candidates=null;s.positioned=true;
                if(s.respawning){s.pulses=inventories.pulseEffects(character(s),System.currentTimeMillis());s.effects=CharacterEffects.read(inventories.gameplay(character(s)),medicines,System.currentTimeMillis());refreshStats(s);s.hp=s.maxHp;s.damageWall=0;s.lastDamage=0;s.stamina=s.maxStamina;locations.observe(character(s),point(s.pos));s.respawnStateSave=savePlayerState(s);}else completeJoin(s);return;}
            if(result==2||now>=s.placementDeadline){s.candidate++;s.placementDeadline=now+3_000_000_000L;if(s.candidate>=s.candidates.length){if(s.respawning){s.respawning=false;s.candidates=null;s.positioned=true;s.deadUntil=now+2_000_000_000L;respawnRetries++;}else remove(s);return;}}
            s.nextPlacement=now+100_000_000L;
        }
        if(now>=s.nextPlacement){World.Vec candidate=point(s.candidates[s.candidate]);s.placement=world.submit(w->w.nativePlacement(candidate));}
    }
    private static long chunkKey(int x,int z){return ((long)x<<32)|(z&0xffffffffL);}
    private void chunk(Session s,int x,int z){
        chunkWindow(s);long key=chunkKey(x,z);if(!s.window.inside(key))return;if(!s.chunks.contains(key)&&s.pendingChunks.size()<256)s.pendingChunks.add(key);
    }
    private void demandChunk(Session s,ChunkManifestPackets.Request request){
        chunkWindow(s);long key=chunkKey(request.x(),request.z());if(!s.window.inside(key))return;
        if(s.voids.contains(key)){enqueue(s,1,VoidChunks.frame(request.x(),request.z()));voidChunks++;s.window.complete(key);return;}
        if(s.deliveries.current(key,terrainProjection.version(request.x(),request.z()),System.nanoTime())){chunkDuplicateDemands++;s.window.complete(key);return;}
        if(s.pendingChunks.contains(key)){if(request.revision()==null||s.cachedRequests.get(key)!=null)s.cachedRequests.put(key,request.revision());return;}
        if(s.pendingChunks.size()>=256){chunkDeferredDemands++;s.chunks.remove(key);s.chunkRevisions.remove(key);s.chunkShownAt.remove(key);s.deliveries.remove(key);if(s.deltas!=null&&s.deltaChunk==key)s.deltas=null;s.window.retry(List.of(key));return;}
        s.pendingChunks.add(key);s.cachedRequests.put(key,request.revision());
    }
    private void releaseChunk(Session s,long key){
        s.pendingChunks.remove(key);s.cachedRequests.remove(key);s.chunks.remove(key);s.chunkRevisions.remove(key);s.chunkShownAt.remove(key);s.deliveries.remove(key);if(s.deltas!=null&&s.deltaChunk==key)s.deltas=null;s.window.retry(List.of(key));chunkReleased++;
    }
    private boolean coasting(Session s) {
        return vehicles.all().stream().anyMatch(c->c.driver==null&&c.simulator==s&&c.state.speed>.05);
    }
    private void chunkWindow(Session s){
        var drone=drones.owned(s);
        boolean exporting=s.exportView.active(System.nanoTime());
        if(exporting && (drone!=null || coasting(s) || s.respawning || !playerRules.editor(character(s),worldEditors))){
            s.exportView.clear();
            exporting=false;
        }
        var focus=exporting ? s.exportView.focus(s.window,s.pos) : VehicleCoastView.update(s.window,s.pos,drone==null?null:drone.state(),drone!=null&&drone.piloting(),vehicles.all().stream().filter(c->c.driver==null&&c.simulator==s&&c.state.speed>.05).map(c->c.state).toList());
        int cx=focus.x(),cz=focus.z();if(cx==s.chunkX&&cz==s.chunkZ){if(focus.changed()){s.windowEpoch++;pruneChunkWindow(s);}return;}
        s.chunkX=cx;s.chunkZ=cz;
        s.windowEpoch++;
        pruneChunkWindow(s);
        for(int radius=0;radius<=2;radius++)for(int dz=-radius;dz<=radius;dz++)for(int dx=-radius;dx<=radius;dx++)if(Math.max(Math.abs(dx),Math.abs(dz))==radius)chunk(s,cx+dx,cz+dz);
    }
    private void pruneChunkWindow(Session s){
        s.faults.prune(s.window);s.voids.removeIf(key->!s.window.inside(key));
        s.pendingChunks.removeIf(key->!s.window.inside(key));s.cachedRequests.keySet().retainAll(s.pendingChunks);
        for(int n=0,limit=Math.min(ChunkWindow.WORK_BUDGET,s.chunks.size());n<limit;n++){Long key=s.chunks.scan();if(!s.window.inside(key)){s.chunks.remove(key);s.chunkRevisions.remove(key);s.chunkShownAt.remove(key);s.deliveries.remove(key);}}
        if(s.deltas!=null&&!s.window.inside(s.deltaChunk))s.deltas=null;
    }
    private void streamManifest(Session s){
        if(s.manifest!=null){
            if(!s.manifest.isDone())return;List<ChunkManifests.Row> rows;
            try{rows=s.manifest.join();}catch(CompletionException failure){manifestFailures++;s.window.retry(s.manifestKeys);s.manifestRetryAt=System.nanoTime()+1_000_000_000L;s.manifest=null;s.manifestKeys=List.of();return;}
            if(s.manifestEpoch!=s.windowEpoch){manifestStale++;s.window.retry(s.manifestKeys);s.manifest=null;s.manifestKeys=List.of();return;}
            List<ChunkManifestPackets.Entry> entries=new ArrayList<>();List<Long> air=new ArrayList<>();
            for(var row:rows){if(row.error()!=null){manifestFailures++;s.faults.failed(row.key(),System.nanoTime());s.window.complete(row.key());continue;}s.faults.resolved(row.key());if(!row.present()){s.pendingChunks.remove(row.key());s.cachedRequests.remove(row.key());s.window.complete(row.key());if(s.rust&&row.edge()&&!s.voids.contains(row.key())){int x=(int)(row.key()>>32),z=(int)row.key();air.add(row.key());entries.add(new ChunkManifestPackets.Entry(x,z,VoidChunks.revision(x,z)));}continue;}if(s.chunks.contains(row.key())){s.window.complete(row.key());continue;}
                // A dirty overlay has another native revision. A null catalogue revision requests
                // the authoritative projected body instead of comparing an obsolete base UUID.
                UUID revision=terrainProjection.version((int)(row.key()>>32),(int)row.key())==0?row.revision():null;
                entries.add(new ChunkManifestPackets.Entry((int)(row.key()>>32),(int)row.key(),revision));
            }
            if(!entries.isEmpty()){byte[] frame=ChunkManifestPackets.frame(entries);if(s.lanes[1].queued.size()+(frame.length+FRAGMENT-1)/FRAGMENT>CHUNK_QUEUE)return;enqueue(s,1,frame);s.voids.addAll(air);manifestsSent++;manifestEntries+=entries.size();}
            s.manifest=null;s.manifestKeys=List.of();
        }
        long now=System.nanoTime();if(now<s.manifestRetryAt)return;s.window.faultRetry(s.faults.ready(now,Math.min(s.window.faultCapacity(),Math.min(32,Math.max(1,chunkSettings.batchSize()/4)))));List<Long> keys=s.window.claim(chunkSettings.batchSize());if(!keys.isEmpty()){s.manifestKeys=keys;s.manifestEpoch=s.windowEpoch;s.manifest=chunkManifests.inspect(keys);}
    }
    private void streamChunks(Session s){
        if(s.teleport!=null)return; // Finish existing frames; never truncate an in-flight stream.
        if(!streamCompleteTiles(s))return;
        if(!streamNativeRepair(s))return;chunkWindow(s);pruneChunkWindow(s);Lane lane=s.lanes[1];if(lane.queued.size()>=CHUNK_REFILL)return;
        // Changes in already visible chunks precede background map loading on the same lane.
        if(!streamBlockChanges(s)||s.completeTiles!=null||lane.queued.size()>=CHUNK_REFILL)return;
        Lane gameplay=s.lanes[0];
        if(gameplay.queued.size()>8||gameplay.sent.size()>=32){
            if(!s.pendingChunks.isEmpty()||s.manifest!=null||s.window.deferred()>0)chunkBackgroundDeferred++;
            return;
        }
        streamManifest(s);int sent=0,requested=0;
        List<Long> deferred=new ArrayList<>();
        // Small acknowledged chunks can fill one tick's budget without buying
        // extra reliable fragments when the channel is already backlogged.
        for(var iterator=s.pendingChunks.iterator();iterator.hasNext()&&sent<24&&requested<48;){
            if(lane.queued.size()>=CHUNK_REFILL)break;
            long key=iterator.next();int x=(int)(key>>32),z=(int)key;requested++;
            TerrainProjection.Prepared prepared=terrainProjection.prepared(x,z);if(prepared==null){iterator.remove();deferred.add(key);continue;}
            // Every initial/re-entry demand needs the current immutable projection. Older
            // snapshots cannot be repaired by deltas that a native commit already retired.
            if(prepared.revision()!=terrainProjection.version(x,z)){iterator.remove();deferred.add(key);continue;}
            UUID cached=s.cachedRequests.get(key);byte[] frame=prepared.frame(cached);
            if(lane.queued.size()+(frame.length+FRAGMENT-1)/FRAGMENT>CHUNK_QUEUE)break;
            if(!s.deliveries.claim(key,prepared.nativeRevision(),prepared.revision(),System.nanoTime())){chunkDuplicateDemands++;s.window.complete(key);s.cachedRequests.remove(key);iterator.remove();continue;}
            if(prepared.nativeRevision().equals(cached))chunkCacheHits++;else chunkFullResponses++;
            enqueue(s,1,frame);s.cachedRequests.remove(key);s.chunks.add(key);s.chunkShownAt.putIfAbsent(key,System.nanoTime());s.window.delivered(key);if(loot!=null)loot.chunkShown(s,key);s.chunkRevisions.put(key,prepared.revision());iterator.remove();sent++;
            if(prepared.completeFrameCount()>0){s.completeTiles=prepared;s.completeTileAt=0;streamCompleteTiles(s);break;}
        }
        s.pendingChunks.addAll(deferred);if(s.completeTiles==null)streamBlockChanges(s);
    }
    /** Complete NBT frames follow their atomic appearance chunk on the same reliable lane. */
    private boolean streamCompleteTiles(Session s){
        if(s.completeTiles==null)return true;Lane lane=s.lanes[1];int budget=2;
        while(s.completeTileAt<s.completeTiles.completeFrameCount()&&budget-->0){byte[] frame=s.completeTiles.completeFrame(s.completeTileAt);int fragments=(frame.length+FRAGMENT-1)/FRAGMENT;if(lane.queued.size()>=CHUNK_REFILL||lane.queued.size()+fragments>MAX_QUEUE)return false;enqueue(s,1,frame);s.completeTileAt++;}
        if(s.completeTileAt==s.completeTiles.completeFrameCount()){s.completeTiles=null;s.completeTileAt=0;return true;}return false;
    }
    private boolean streamBlockChanges(Session s){
        if(s.deltas==null){for(int n=0,limit=Math.min(ChunkWindow.WORK_BUDGET,s.chunks.size());n<limit;n++){long key=s.chunks.scan(1);if(!s.window.inside(key))continue;int x=(int)(key>>32),z=(int)key;long sent=s.chunkRevisions.getOrDefault(key,0L);if(terrainProjection.version(x,z)<=sent)continue;
            TerrainProjection.Changes changes=terrainProjection.changes(x,z,sent);
            if(changes==null)continue;
            if(changes.usable(sent)){
                byte[] frame=BlockDeltaPackets.frame(x,z,changes,sent);Lane output=s.lanes[1];int fragments=(frame.length+FRAGMENT-1)/FRAGMENT;
                if(output.queued.size()>32||output.sent.size()>32||output.queued.size()+fragments>MAX_QUEUE)return true;
                if(frame.length>0)enqueue(s,1,frame);s.chunkRevisions.put(key,changes.revision());return true;
            }
            TerrainProjection.Prepared prepared=terrainProjection.prepared(x,z);if(prepared==null||prepared.revision()<=sent)continue;s.deltaChunk=key;s.deltas=prepared;s.deltaAt=prepared.after(sent);break;}}
        if(s.deltas==null)return true;Lane lane=s.lanes[1];
        if(s.deltas.refreshChunk(s.deltaAt,s.chunkRevisions.getOrDefault(s.deltaChunk,0L))){
            // Called once per gameplay tick. Queue/window backpressure bounds transport work;
            // a global 250ms delay made a hundred dirty chunks take over25 seconds to arrive.
            long now=System.nanoTime();
            TerrainProjection.Prepared latest=terrainProjection.prepared((int)(s.deltaChunk>>32),(int)s.deltaChunk);if(latest!=null&&latest.revision()>s.deltas.revision())s.deltas=latest;
            // The same reliable lane already bounds in-flight packets. Requiring an
            // almost empty window here starves visible edits during sustained streaming.
            byte[] frame=s.deltas.frame();if(lane.queued.size()+(frame.length+FRAGMENT-1)/FRAGMENT>CHUNK_QUEUE)return false;
            enqueue(s,1,frame);if(loot!=null)loot.chunkShown(s,s.deltaChunk);s.completeTiles=s.deltas.completeFrameCount()>0?s.deltas:null;s.completeTileAt=0;streamCompleteTiles(s);if(s.deltas.tileRefresh())tileRefreshes++;else bulkBlockRefreshes++;s.deliveries.record(s.deltaChunk,s.deltas.nativeRevision(),s.deltas.revision(),now);s.chunkRevisions.put(s.deltaChunk,s.deltas.revision());s.deltas=null;return true;
        }
        int budget=32;
        while(s.deltaAt<s.deltas.deltas().size()&&budget-->0&&lane.queued.size()<256){var delta=s.deltas.deltas().get(s.deltaAt++);int x=((int)(s.deltaChunk>>32))*16+(delta.cell()&15),z=((int)s.deltaChunk)*16+((delta.cell()>>>4)&15);enqueue(s,1,GamePackets.block(x,delta.cell()>>>8,z,delta.voxel().id(),delta.voxel().metadata()));}
        if(s.deltaAt==s.deltas.deltas().size()){s.chunkRevisions.put(s.deltaChunk,s.deltas.revision());s.deltas=null;}
        return true;
    }
    private void advanceSpawn(Session s,long now){
        if(s.requestedSpawn==null)return;
        if(s.spawnCheck!=null){if(!s.spawnCheck.isDone())return;int result;try{result=s.spawnCheck.join();}catch(Exception failed){result=failed.getCause() instanceof RejectedExecutionException?0:2;}s.spawnCheck=null;
            if(result==1){s.spawnSave=locations.setSpawn(s.spawnScope,s.requestedSpawn);s.requestedSpawn=null;return;}
            if(result==2||now>=s.spawnDeadline){s.requestedSpawn=null;enqueue(s,0,GamePackets.chat("Точка спавна недоступна или перекрыта блоками."));return;}s.nextSpawnCheck=now+100_000_000L;
        }
        if(now>=s.nextSpawnCheck){World.Vec target=s.requestedSpawn;s.spawnCheck=world.submit(w->w.nativePlacement(target));}
    }
    private long fallsCaught;
    /** Two bases of this Map are made by szserver.world.BaseCopies. */
    private boolean baseCopies;
    private boolean absent(World.Vec p){return regions!=null&&regions.absent((int)Math.floor(p.x()/16),(int)Math.floor(p.z()/16));}
    private void teleport(Session s,TeleportCommands.Request request,String reply){
        if(vehicles.driving(s)!=null)throw new IllegalArgumentException("exit_vehicle_first");if(s.teleport!=null)throw new IllegalArgumentException("teleport_busy");if(s.respawning)throw new IllegalArgumentException("teleport_not_available");
        World.Vec target=request.position();if(request.player()!=null){String name=TeleportCommands.foldName(request.player());Session other=sessions.values().stream().filter(p->p.ready&&!p.respawning&&TeleportCommands.foldName(p.grant.name()).equals(name)).findFirst().orElseThrow(()->new IllegalArgumentException("teleport_player_not_found"));target=point(other.pos);}
        CharacterLocations.validPosition(target);
        if(absent(target))throw new IllegalArgumentException("Этого места нет на карте сервера.");if(baseCopies)target=MissingPlaces.above(target);
        if(loot!=null)loot.close(s);
        s.portalLookup.clear();s.teleport=new Teleport(target,request.surface(),reply,System.nanoTime());
    }
    private CompletableFuture<World.PortalQuery> queryPortal(PortalLookup.Request request){
        portalQueries++;return world.submit(owner->owner.portalQuery(request.source(),request.interaction(),request.objectId(),request.selector()));
    }
    private record PortalStatus(long life,CompletableFuture<World.PortalQuery> result){}
    /** Rust client: usable state of a door, asked every 20 s per door, see World.portalUsable. */
    private record DoorQuestion(long until,CompletableFuture<Boolean> answer){}
    private void askDoor(Session s,UUID id,long until){World.Vec at=point(s.pos);s.doorQuestions.put(id,new DoorQuestion(until,world.submit(w->w.portalUsable(at,id))));}
    private void answerDoors(Session s,long now){
        if(s.doorQuestions.isEmpty())return;int budget=16;
        for(var row:List.copyOf(s.doorQuestions.entrySet())){
            if(budget--<=0)return;var question=row.getValue();if(!question.answer().isDone())continue;s.doorQuestions.remove(row.getKey());Boolean usable=null;
            try{usable=question.answer().join();}catch(RuntimeException unavailable){/* asked again below */}
            if(usable==null&&now<question.until()){askDoor(s,row.getKey(),question.until());continue;} // index still loading
            enqueue(s,0,szserver.client.PortalPackets.status(row.getKey(),Boolean.TRUE.equals(usable)));
        }
    }
    private void portalStatus(Session s,UUID id){
        if(s.rust){if(s.ready&&!s.doorQuestions.containsKey(id)&&s.doorQuestions.size()<64)askDoor(s,id,System.nanoTime()+3_000_000_000L);return;}
        if(!s.ready||s.portalStatuses.containsKey(id)||s.portalStatuses.size()>=16)return;World.Vec source=point(s.pos);s.portalStatuses.put(id,new PortalStatus(s.life,world.submit(w->w.portalQuery(source,true,id,0))));
    }
    private void advancePortalStatuses(Session s){
        int budget=8;for(var iterator=s.portalStatuses.entrySet().iterator();iterator.hasNext()&&budget>0;){var row=iterator.next();var pending=row.getValue();if(!pending.result().isDone())continue;budget--;iterator.remove();boolean enabled=false;
            try{var result=pending.result().join();var hit=result.activation();enabled=s.ready&&s.hp>0&&!s.respawning&&s.life==pending.life()&&result.sceneEpoch()==world.portalEpoch()&&hit!=null&&hit.portal().contains(point(s.pos),true);}catch(RuntimeException invalid){/* Unavailable or cold portals are retried by the native status poll. */}
            enqueue(s,0,szserver.client.PortalPackets.status(row.getKey(),enabled));
        }
    }
    /** A door press is retried for one second: PortalLookup drops a waiting press as soon as the player moves,
     * and the Rust client sends its position every tick. The 6 m range is checked on every try. */
    private boolean pendingDoor(Session s,long now){if(s.portalUse==null)return false;if(now<s.portalUseUntil)return true;s.portalUse=null;return false;}
    private void retryDoor(Session s,long now){if(pendingDoor(s,now)&&!s.portalLookup.busy())requestPortal(s,s.portalUse);}
    private void requestPortal(Session s,boolean interaction){
        if(!interaction&&pendingDoor(s,System.nanoTime())){retryDoor(s,System.nanoTime());return;}
        long now=System.nanoTime();if(!s.ready||s.respawning||s.teleport!=null||now<s.portalUntil)return;
        s.portalLookup.request(point(s.pos),interaction,s.life,ThreadLocalRandom.current().nextInt(1_000_000)/1_000_000d,now,this::queryPortal);
    }
    private void requestPortal(Session s,UUID objectId){
        long now=System.nanoTime();if(!s.ready||s.hp<=0||s.respawning||s.teleport!=null||now<s.portalUntil)return;
        s.portalLookup.request(point(s.pos),true,s.life,ThreadLocalRandom.current().nextInt(1_000_000)/1_000_000d,objectId,now,this::queryPortal);
    }
    private void sceneInteraction(Session s,UUID id){long now=System.nanoTime();if(!s.ready||s.hp<=0||s.respawning||s.teleport!=null||s.sceneInteraction!=null||now-s.sceneInteractionAt<100_000_000L)return;s.sceneInteractionAt=now;s.sceneInteraction=sceneAccess.interact(id,point(s.pos),sceneScope(s));}
    private WorldBorder border;
    private void advanceBorder(Session s,long now){
        if(border==null||!s.ready||tick%5!=0)return;
        switch(border.step(s.border,s.pos[0],s.pos[2],s.hp>0&&!s.respawning&&s.teleport==null&&s.gameplayMode==PlayerRules.Mode.STALKER,now)){
            case WARN->enqueueOrRetire(s,WorldBorder.packet(true));
            case CLEAR->enqueueOrRetire(s,WorldBorder.packet(false));
            case DIE->{enqueueOrRetire(s,WorldBorder.packet(false));damage(null,DeathSource.BORDER,s,1_000_000,null,s.pos,new double[3],false);}
            default->{}
        }
    }
    private void advancePortal(Session s,long now){
        advanceBorder(s,now);
        if(s.sceneInteraction!=null&&s.sceneInteraction.isDone()){try{s.sceneInteraction.join();}catch(RuntimeException failure){sceneFailed++;}s.sceneInteraction=null;}
        advancePortalStatuses(s);answerDoors(s,now);retryDoor(s,now);
        if(s.ready&&s.hp>0&&!s.respawning&&s.teleport==null){
            var back=s.fall.check(point(s.pos),now,new World.Vec(spawn[0],spawn[1],spawn[2]));if(back!=null){fallsCaught++;teleport(s,new TeleportCommands.Request(back,null,false),"Ты провалился под карту и возвращён назад.");return;}
        }
        if(baseCopies&&s.ready&&s.hp>0&&!s.respawning&&s.teleport==null&&now>=s.portalUntil){
            var out=MissingPlaces.exit(point(s.pos));if(out!=null){s.portalUntil=now+2_000_000_000L;teleport(s,new TeleportCommands.Request(out,null,false),"Ты вышел наружу.");return;}
        }
        if(!s.portalLookup.busy())return;try{var result=s.portalLookup.advance(point(s.pos),s.life,s.ready&&!s.respawning&&s.teleport==null&&now>=s.portalUntil,now,world::portalEpoch,this::queryPortal);
        if(result.failed()){portalErrors++;enqueue(s,0,GamePackets.chat("portal_activation_failed"));return;}
        var activation=result.activation();if(activation!=null){s.portalUse=null;s.portalUntil=now+(long)(activation.portal().parameters().cooldown()*1_000_000_000L);World.Vec target=activation.target();
            var inside=baseCopies?MissingPlaces.enter(activation.portal().position(),target):null;if(inside!=null)target=inside;
            if(absent(target)){portalsShut++;enqueue(s,0,GamePackets.chat("Эта дверь ведёт в место, которого нет на карте сервера."));return;}
            teleport(s,new TeleportCommands.Request(target,null,false),"Переход через портал выполнен.");portalActivations++;}}catch(RuntimeException invalid){s.portalLookup.clear();portalErrors++;enqueue(s,0,GamePackets.chat("portal_activation_failed"));}
    }
    private void advanceTeleport(Session s,long now){
        Teleport op=s.teleport;if(op==null)return;
        try{
            if(op.phase<3&&now>op.deadline)throw new IllegalArgumentException("teleport_terrain_or_transport_timeout");
            if(op.phase==0){
                if(op.surface){if(op.height!=null){if(!op.height.isDone())return;int y=op.height.join();op.height=null;if(y>=0){op.target=new World.Vec(op.target.x(),y,op.target.z());op.surface=false;}else op.nextRetry=now+100_000_000L;}if(op.surface){if(now>=op.nextRetry){int x=(int)Math.floor(op.target.x()),z=(int)Math.floor(op.target.z());op.height=world.submit(owner->owner.surfaceHeight(x,z));}return;}}
                op.center=terrainProjection.prepared((int)Math.floor(op.target.x()/16),(int)Math.floor(op.target.z()/16));if(op.center==null)return;op.phase=1;
            }
            Lane lane=s.lanes[1];if(op.phase==1){if(!streamCompleteTiles(s))return;if(!lane.queued.isEmpty()||!lane.sent.isEmpty()||inventories.busy(character(s)))return;enqueue(s,1,op.center.frame());s.completeTiles=op.center.completeFrameCount()>0?op.center:null;s.completeTileAt=0;op.phase=2;return;}
            if(op.phase==2){if(!streamCompleteTiles(s))return;if(!lane.queued.isEmpty()||!lane.sent.isEmpty()||inventories.busy(character(s)))return;op.save=locations.teleport(character(s),op.target);op.phase=3;return;}
            if(!op.save.isDone()||inventories.busy(character(s)))return;op.save.join();
            releaseAnomalies(s);s.pos=vector(op.target);s.life++;s.speed=0;s.posture.reset();s.mode=0;s.ground=true;s.handOverride=null;s.visualHand=-1;s.grenadeUse.cancel();s.animation.reset();syncLoadoutHand(s);s.teleportGuard.install(op.target,now);
            s.worldItemsSeen.clear();if(loot!=null)loot.forgetBags(s);s.lastMovementConfigurationSent=null;
            s.exportView.clear();s.chunks.clear();s.voids.clear();s.chunkRevisions.clear();s.chunkShownAt.clear();s.cachedRequests.clear();s.deliveries.clear();s.faults.clear();s.manifestRetryAt=0;s.deltas=null;s.completeTiles=null;s.completeTileAt=0;s.pendingChunks.clear();s.chunkX=Integer.MIN_VALUE;s.window.reset();s.windowEpoch++;
            long key=chunkKey((int)Math.floor(op.target.x()/16),(int)Math.floor(op.target.z()/16));s.chunks.add(key);s.chunkShownAt.put(key,now+ACTOR_CHUNK_SETTLE/2); /* sent before the jump: the client may drop it and ask again */if(loot!=null)loot.chunkShown(s,key);s.chunkRevisions.put(key,op.center.revision());s.bots.clear();s.botHealth.clear();s.botMaximum.clear();s.botAppearances.clear();s.botReplication.reset();
            s.velocity=new double[3];s.motion.reset();enqueue(s,0,Wire.concat(scaledReady(s),GamePackets.velocityReset()));loadout(s);sendPermissions(s,true);enqueue(s,0,GamePackets.attributes(++tick,0,playerRelations(s)));enqueue(s,0,inventories.quickSlotsFrame(character(s)));sendEffects(s,List.of(),s.effects.active(System.currentTimeMillis()));sendPulseEffects(s,List.of(),s.pulses.effects(System.currentTimeMillis()));sendSickness(s,true);
            for(Session other:sessions.values())if(other!=s&&other.ready){enqueue(other,0,GamePackets.teleportMovement(tick,s.entity,s.pos,s.yaw,s.pitch));enqueue(s,0,Wire.concat(Wire.frame(2028,Wire.bytes(out->out.writeInt(other.entity))),GamePackets.spawn(other.entity,other.grant.name(),other.pos,other.yaw,other.pitch),GamePackets.attributes(tick,other.entity,equipment(other)),GamePackets.attributes(tick,other.entity,remoteHand(other)),GamePackets.attributes(tick,other.entity,playerRelations(other)),GamePackets.vitals(tick,other.entity,other.hp,other.maxHp,other.animation.aiming()),knockShown(other)));}
            resetPoses(s);s.teleport=null;teleports++;chunkWindow(s);enqueue(s,0,GamePackets.chat(op.reply));if(op.respawnRequested&&s.hp<=0)beginRespawn(s);
        }catch(Exception error){s.teleport=null;teleportErrors++;enqueue(s,0,GamePackets.chat(Objects.toString(error.getMessage(),"teleport_failed")));if(op.respawnRequested&&s.hp<=0)beginRespawn(s);}
    }
    private void beginRespawn(Session s){releaseAnomalies(s);s.grenadeDeath=null;s.motion.reset();s.animation.reset();s.posture.reset();s.mode=0;s.speed=0;s.ground=true;s.portalLookup.clear();s.teleportGuard.clear();s.respawning=true;s.life++;beginPlacement(s,placementCandidates(s,false));}
    private boolean piloting(Session s){var drone=drones.owned(s);return vehicles.driving(s)!=null||drone!=null&&drone.piloting();}
    private byte[] animation(Session s){boolean window=vehicleActions.windowView(s,System.nanoTime());int stance=CommandSupport.stance(s.forcedAnimation);return s.animation.component(s.animation.snapshot(window?0:stance>=0?stance:s.posture.locomotion(),window?0:stance>=0?stance:s.posture.previous(),window?0:s.mode,window?0:CharacterScale.animationSpeed(s.speed,s.characterScale),s.ground,s.yaw,piloting(s)&&!window,s.characterScale));}
    private void fpvPose(Session s){s.motion.reset();s.velocity=new double[3];s.animation.reset();s.posture.set(piloting(s)?11:0,piloting(s)?11:0);s.mode=0;s.speed=0;for(Session viewer:new ArrayList<>(sessions.values()))if(viewer.ready)enqueueOrRetire(viewer,GamePackets.attributes(tick,viewer==s?0:s.entity,Map.of(201,new byte[]{0})));}
    private String effectivePose(Session s){var drone=drones.owned(s);return vehicles.driving(s)!=null?(vehicleActions.windowView(s,System.nanoTime())?null:"SIT"):drone!=null&&drone.piloting()?"pda_sit_idle":s.forcedAnimation;}
    private void pose(Session viewer,int entity,String name,boolean force){
        if(!force&&viewer.poses.containsKey(entity)&&Objects.equals(viewer.poses.get(entity),name))return;
        if(!force&&name==null&&!viewer.poses.containsKey(entity))return;
        if(viewer.rust){viewer.poses.put(entity,name);return;} // the stance is in the animation data
        enqueue(viewer,0,CommandSupport.pose(entity,++poseRevision,name));viewer.poses.put(entity,name);
    }
    private void playerPoses(Session viewer){pose(viewer,0,effectivePose(viewer),false);for(Session other:sessions.values())if(other!=viewer&&other.ready)pose(viewer,other.entity,effectivePose(other),false);}
    private void resetPoses(Session viewer){viewer.replication.reset();viewer.botReplication.reset();viewer.cloneReplication.reset();for(Session other:sessions.values())other.replication.forget(viewer.entity);viewer.poses.clear();clones.forget(viewer);pose(viewer,0,effectivePose(viewer),true);}
    private byte[] scaledReady(Session s){return packets.ready(s.pos,tick,s.yaw,s.pitch,movementConfiguration(s),s.characterScale);}
    private void sendScale(Session viewer,Session actor){if(viewer.scaleCapable)enqueueOrRetire(viewer,CharacterScale.frame(viewer==actor?0:actor.entity,++scaleRevision,new playerscale.ScaleValue(actor.characterScale)));}
    private void sendCloneScale(Session viewer,PlayerClones.Clone<Session> clone){if(viewer.scaleCapable)enqueueOrRetire(viewer,CharacterScale.frame(clone.entity,++scaleRevision,new playerscale.ScaleValue(clone.state.scale)));}
    private void removeScale(Session viewer,int entity){if(viewer.scaleCapable)enqueueOrRetire(viewer,CharacterScale.remove(entity,++scaleRevision));}
    private void scaleHello(Session s,byte[] body){
        playerscale.ScaleProtocol.hello(body);long now=System.nanoTime();if(!s.ready||now-s.scaleHelloAt<250_000_000L)return;s.scaleHelloAt=now;boolean first=!s.scaleCapable;s.scaleCapable=true;
        for(Session actor:List.copyOf(sessions.values()))if(actor.ready)sendScale(s,actor);
        for(var clone:clones.all())if(clone.recipients.contains(s))sendCloneScale(s,clone);
        if(first&&s.configuredScale!=s.characterScale)s.scaleRestore=true;
    }
    private void requestScale(Session requester,CharacterScale.Command request){
        if(!playerRules.entitled(character(requester)))throw new IllegalArgumentException("scale_requires_admin");
        Session target=requester;if(request.target()!=null){target=null;for(Session candidate:sessions.values())if(candidate.ready&&candidate.grant.name().equalsIgnoreCase(request.target())){if(target!=null)throw new IllegalArgumentException("scale_target_ambiguous");target=candidate;}}
        if(target==null||!target.ready||target.hp<=0||target.respawning||target.teleport!=null||target.scaleSaving||target.scaleChange!=null||inventories.busy(character(target)))throw new IllegalArgumentException("scale_target_not_ready");
        if(!target.scaleCapable&&request.scale().factor()!=1)throw new IllegalArgumentException("scale_client_required");
        if(vehicles.driving(target)!=null)throw new IllegalArgumentException("exit_vehicle_first");
        // A grounded native controller retains downward gravity velocity after clipping.
        if(!target.ground||target.speed>.05)throw new IllegalArgumentException("scale_stand_still");
        double[] at=target.pos.clone();double radius=CharacterScale.radius(request.scale().factor()),height=CharacterScale.height(0,request.scale().factor());
        target.scaleRestore=false;target.scaleChange=new ScaleChange(requester,at,request.scale(),world.submit(w->w.characterResize(point(at),radius,height)).thenCompose(future->future),System.nanoTime()+3_000_000_000L);
    }
    private void advanceScale(Session target,long now){
        if(target.scaleRestore&&target.scaleChange==null&&!target.scaleSaving&&target.ready&&target.ground&&target.speed<=.05&&target.hp>0&&!target.respawning&&target.teleport==null&&vehicles.driving(target)==null){
            target.scaleRestore=false;double[] at=target.pos.clone();var scale=new playerscale.ScaleValue(target.configuredScale);
            target.scaleChange=new ScaleChange(null,at,scale,world.submit(w->w.characterResize(point(at),CharacterScale.radius(scale.factor()),CharacterScale.height(0,scale.factor()))).thenCompose(future->future),now+3_000_000_000L);
        }
        ScaleChange pending=target.scaleChange;if(pending==null)return;
        if(!pending.query().isDone()&&now<pending.deadline())return;target.scaleChange=null;
        Session requester=pending.requester();
        if(requester!=null&&(sessions.get(requester.address)!=requester||!playerRules.entitled(character(requester)))||!target.ready||target.hp<=0||target.respawning||target.teleport!=null)return;
        int result=0;try{if(pending.query().isDone())result=pending.query().join();}catch(Exception failure){result=0;}
        if(result!=1){lastScaleError="scale_placement_"+result;pending.query().cancel(false);enqueueOrRetire(requester==null?target:requester,GamePackets.chat(result==2?"Недостаточно места для такого размера.":"Место ещё загружается, повтори команду."));return;}
        if(requester==null){applyScale(target,pending.scale());return;}
        target.scaleSaving=true;
        inventories.scale(character(target),pending.scale(),()->{
            target.scaleSaving=false;if(sessions.get(target.address)!=target)return;target.configuredScale=pending.scale().factor();applyScale(target,pending.scale());
            if(sessions.get(requester.address)==requester)enqueueOrRetire(requester,GamePackets.chat("Размер "+target.grant.name()+": "+target.characterScale));
        },error->{target.scaleSaving=false;if(sessions.get(requester.address)==requester)enqueueOrRetire(requester,GamePackets.chat(error));});
    }
    private void applyScale(Session target,playerscale.ScaleValue scale){
        target.characterScale=scale.factor();enqueueOrRetire(target,scaledReady(target));for(Session viewer:List.copyOf(sessions.values()))if(viewer.ready)sendScale(viewer,target);
    }
    private void completion(Session s,byte[] body){long now=System.nanoTime();if(body.length!=1||body[0]!=1||s.lastCompletion!=0&&now-s.lastCompletion<250_000_000L)return;s.lastCompletion=now;completionRequests++;enqueue(s,0,CommandSupport.catalog(clones.catalog(),sessions.values().stream().filter(p->p.ready).map(p->p.grant.name()).distinct().sorted().toList()));}
    private Map<Integer,byte[]> hand(Session s){
        return HandPackets.attributes(s.handContainer,s.holstered,s.handOverride,s.scannerOut?s.scanner:s.lastTool);
    }
    private Map<Integer,byte[]> remoteHand(Session s){
        return s.visualHand==-1?hand(s):HandPackets.attributes(s.visualHand,false,null);
    }
    private boolean commandRuntime(Session s,String text){
        String verb=CommandSupport.verb(text);if(!Set.of("/clone","/anim","/apply","/help","/stats","/scale","/suicide","/kill").contains(verb))return false;
        try{List<String> words=verb.equals("/apply")?CommandSupport.split(text):CommandSupport.words(text);
            switch(verb){
                case "/scale" -> {requestScale(s,CharacterScale.command(text));}
                case "/clone" -> {if(words.size()>2)throw new IllegalArgumentException("/clone [\"ник\"]");if(s.hp<=0||s.respawning||inventories.busy(character(s)))throw new IllegalArgumentException("clone_player_not_ready");
                    var state=new PlayerClones.Snapshot(s.pos,s.yaw,s.pitch,s.maxHp,equipment(s),hand(s),s.stats,animation(s),inventory(s).at(new Inventory.Address(0,1,0)),s.faction,s.animation.aiming(),s.posture.locomotion(),s.characterScale);
                    var clone=clones.create(character(s),words.size()==2?words.get(1):null,s.hp,state);enqueue(s,0,GamePackets.chat("Создан клон "+clone.name+" ("+clone.code+"). Здоровье: "+clone.health));}
                case "/anim" -> {if(words.size()==2){s.forcedAnimation=CommandSupport.normalizeAnimation(words.get(1));if("SIT".equals(s.forcedAnimation))s.animation.sit(new PlayerAnimationPackets.Seat(s.yaw,"NONE_0",false));for(Session viewer:sessions.values())if(viewer.ready)pose(viewer,viewer==s?0:s.entity,effectivePose(s),true);}
                    else if(words.size()==4&&words.get(1).equalsIgnoreCase("clone")){var clone=clones.find(words.get(2));clone.animation=CommandSupport.normalizeAnimation(words.get(3));for(Session viewer:List.copyOf(clone.recipients))pose(viewer,clone.entity,clone.animation,true);}
                    else throw new IllegalArgumentException("/anim <анимация|clear> | clone <код|имя> <анимация|clear>");enqueue(s,0,GamePackets.chat("Анимация изменена."));}
                case "/apply" -> {if(!playerRules.entitled(character(s)))throw new IllegalArgumentException("apply_requires_admin");if(words.size()!=3)throw new IllegalArgumentException("/apply device|armor|skin|backpack|container|primary|secondary|melee <ID>");
                    PlayerCommands.Apply apply=PlayerCommands.apply(text);int container=apply.container(),factory=apply.factory();inventories.applyEquipment(character(s),container,factory,plan->inventoryChanged(s,plan,()->enqueue(s,0,GamePackets.chat("Экипировка изменена."))),error->enqueue(s,0,GamePackets.chat(error)));}
                case "/suicide","/kill" -> {SuicideCommand.parse(text);suicide(s);}
                case "/help" -> {if(words.size()!=1)throw new IllegalArgumentException("/help");enqueue(s,0,GamePackets.chat(CommandSupport.help()));}
                case "/stats" -> {if(words.size()!=1)throw new IllegalArgumentException("/stats");enqueue(s,0,GamePackets.chat(CommandSupport.artifactStats(inventories.artifactStats(character(s)))));}
            }
        }catch(IllegalArgumentException error){if(verb.equals("/scale"))lastScaleError=Objects.toString(error.getMessage(),"scale_failed");enqueue(s,0,GamePackets.chat(Objects.toString(error.getMessage(),"command_invalid")));}return true;
    }
    private void cloneInterest(Session viewer){
        List<PlayerReplication.State> states=new ArrayList<>();int spawned=0;for(var clone:clones.all()){
            boolean visible=distance(viewer.pos,clone.state.position)<=PlayerClones.RANGE,known=clone.recipients.contains(viewer);
            if(!visible&&known){clone.recipients.remove(viewer);viewer.poses.remove(clone.entity);viewer.cloneReplication.forget(clone.entity);enqueue(viewer,0,Wire.frame(2028,Wire.bytes(out->out.writeInt(clone.entity))));}
            else if(visible){if(!known){if(spawned++>=8)continue;sendCloneScale(viewer,clone);enqueue(viewer,0,Wire.concat(GamePackets.spawn(clone.entity,clone.name,clone.state.position,clone.state.yaw,clone.state.pitch),GamePackets.attributes(tick,clone.entity,clone.state.equipment),GamePackets.attributes(tick,clone.entity,Factions.attributes(clone.state.faction)),GamePackets.attributes(tick,clone.entity,clone.state.hand),GamePackets.vitals(tick,clone.entity,clone.health,clone.state.maximum,clone.state.aiming),GamePackets.movement(tick,clone.entity,clone.state.position,clone.state.yaw,clone.state.pitch,clone.state.movement)));clone.recipients.add(viewer);pose(viewer,clone.entity,clone.animation,true);}else pose(viewer,clone.entity,clone.animation,false);}
            if(visible&&clone.recipients.contains(viewer))states.add(new PlayerReplication.State(clone.entity,clone.state.position,clone.state.yaw,clone.state.pitch,clone.state.movement));
        }
        // Clone renderers bind asynchronously too; a single creation transform is not a baseline acknowledgement.
        Lane output=viewer.lanes[0];if(output.queued.size()>32||output.sent.size()>=WINDOW){replicationDeferred++;return;}
        var delivery=viewer.cloneReplication.prepare(tick,viewer.entity,states);if(delivery!=null){int fragments=(delivery.frame().length+FRAGMENT-1)/FRAGMENT;if(output.queued.size()+fragments<=MAX_QUEUE){enqueue(viewer,0,delivery.frame());delivery.accepted().run();replicationFrames++;replicationRecords+=delivery.records();replicationBytes+=delivery.frame().length;}else replicationDeferred++;}
    }
    private void damageClone(Session attacker,PlayerClones.Clone<Session> clone,float amount,double[] impact,double[] impulse,boolean head){damageClone(attacker,attacker.grant.name(),clone,amount,impact,impulse,head);}
    private void damageClone(Session attacker,String killerName,PlayerClones.Clone<Session> clone,float amount,double[] impact,double[] impulse,boolean head){damageClone(attacker,killerName,clone,amount,impact,impulse,head,new double[3]);}
    private void damageClone(Session attacker,String killerName,PlayerClones.Clone<Session> clone,float amount,double[] impact,double[] impulse,boolean head,double[] velocity){
        if(attacker!=null&&attacker.gameplayMode!=PlayerRules.Mode.STALKER&&!administrator(attacker)||!clones.live(clone)||clone.health<=0||!Float.isFinite(amount)||amount<=0)return;float applied=Math.min(clone.health,amount);clones.damage(clone,amount);cloneHits++;
        if(clone.health>0)for(Session viewer:List.copyOf(clone.recipients))if(sessions.get(viewer.address)==viewer)enqueueOrRetire(viewer,GamePackets.vitals(tick,clone.entity,clone.health,clone.state.maximum,clone.state.aiming));
        if(attacker!=null&&sessions.get(attacker.address)==attacker)enqueueOrRetire(attacker,GamePackets.hit(head,applied,clone.health==0,false));
        if(clone.health>0)return;cloneKills++;Set<Session> recipients=new HashSet<>(clone.recipients);if(attacker!=null&&sessions.get(attacker.address)==attacker)recipients.add(attacker);List<Session> viewers=recipients.stream().filter(v->sessions.get(v.address)==v&&v.ready).toList();var added=corpses.create(System.nanoTime(),viewers.stream().map(v->new Recipient(v.address,v.incarnation)).toList());corpseDespawn(added.evicted());
        corpseDonors.put(added.corpse().entity(),new CorpseDonor(clone.entity,true));retainedDonors.add(clone.entity);
        byte[] corpse=GamePackets.corpse(added.corpse().entity(),clone.entity,clone.code,clone.state.position,PlayerAnimationPackets.bodyHeading(clone.state.movement,clone.state.yaw),velocity,impact,impulse,clone.state.armor,null,clone.state.scale);
        for(Session viewer:viewers){viewer.poses.remove(clone.entity);viewer.cloneReplication.forget(clone.entity);enqueueOrRetire(viewer,Wire.concat(GamePackets.movement(tick,clone.entity,clone.state.position,clone.state.yaw,clone.state.pitch,clone.state.movement),corpse,GamePackets.vitals(tick,clone.entity,0,clone.state.maximum,false)));}
        clones.remove(clone,false);if(attacker!=null&&sessions.get(attacker.address)==attacker)enqueueOrRetire(attacker,GamePackets.killNotification(clone.code));if(attacker!=null)for(Session viewer:viewers)enqueueOrRetire(viewer,GamePackets.killFeed(clone.code,killerName));
    }
    private void receiveChat(Session s,byte[] body){
        try{
            ChatPackets.Request request=ChatPackets.request(body);
            var channel=request.channel();
            if(channel==ChatPackets.Channel.COMMAND){chat(s,request.text());return;}
            long timestamp=System.currentTimeMillis();
            if(channel==ChatPackets.Channel.PRIVATE){
                var message=ChatPackets.privateMessage(request.text());
                Session target=socialTarget(message.recipient());
                if(target!=s)enqueueOrRetire(target,ChatPackets.player(channel,s.grant.name(),message.text(),timestamp));
                enqueueOrRetire(s,ChatPackets.player(ChatPackets.Channel.PRIVATE_SENT,s.grant.name(),target.grant.name()+": "+message.text(),timestamp));
                return;
            }
            var party=channel==ChatPackets.Channel.PARTY?squads.members(squadPlayer(s)):null;
            if(party!=null&&party.isEmpty())throw new IllegalArgumentException("Вы не в отряде.");
            byte[] packet=ChatPackets.player(channel,s.grant.name(),request.text(),timestamp);
            for(Session other:new ArrayList<>(sessions.values()))
                if(other.ready&&(party==null||party.contains(other.incarnation)))enqueueOrRetire(other,packet);
        }catch(IOException|IllegalArgumentException error){enqueue(s,0,GamePackets.chat(Objects.toString(error.getMessage(),"Некорректное сообщение чата.")));}
    }
    /** Menu requests and the existing development command share one durable inventory mutation. */
    private void changeFaction(Session s,String requested){
        String faction=Factions.normalize(requested);
        if(!s.ready||s.respawning||s.hp<=0){enqueueOrRetire(s,GamePackets.chat("Сейчас нельзя изменить фракцию"));return;}
        if(s.factionChanging){enqueueOrRetire(s,GamePackets.chat("Переход во фракцию ещё сохраняется"));return;}
        boolean first=s.choosingFaction;if(first&&!FactionChoice.SIDES.contains(faction))return;
        if(s.faction.equals(faction)&&!first){enqueueOrRetire(s,allianceState.frame());return;}
        s.factionChanging=true;
        inventories.faction(character(s),faction,()->{s.factionChanging=false;if(sessions.get(s.address)!=s)return;s.faction=inventories.faction(character(s));int revision=++tick;enqueueOrRetire(s,GamePackets.attributes(revision,0,playerRelations(s)));enqueueOrRetire(s,allianceState.frame());for(Session viewer:new ArrayList<>(sessions.values()))if(viewer!=s&&viewer.ready)enqueueOrRetire(viewer,GamePackets.attributes(revision,s.entity,playerRelations(s)));if(first)firstFaction(s);else enqueueOrRetire(s,GamePackets.chat("Фракция изменена: "+s.faction));},error->{s.factionChanging=false;if(sessions.get(s.address)==s)enqueueOrRetire(s,GamePackets.chat(error));});
    }
    /** Faction saved: close the window and move a player who is still at the world spawn to the faction's start base. */
    private void firstFaction(Session s){
        s.choosingFaction=false;enqueueOrRetire(s,FactionChoice.close());World.Vec start=factionChoice.start(s.faction);
        double[] spawn=spawn(s);if(start==null||Math.hypot(s.pos[0]-spawn[0],s.pos[2]-spawn[2])>60)return;
        try{teleport(s,new TeleportCommands.Request(start,null,false),s.faction.equals("bandit")?"Ты среди бандитов. Наёмники и «Завет» тебе друзья, сталкеры, «Рубеж» и «Заря» — враги.":"Ты среди сталкеров. «Рубеж» и «Заря» тебе друзья, бандиты, наёмники и «Завет» — враги.");
            locations.setSpawn(character(s),start);}
        catch(IllegalArgumentException busy){enqueueOrRetire(s,GamePackets.chat("База твоей стороны: /tp "+start.x()+" "+start.y()+" "+start.z()));}
    }
    private void advanceAlliance(){
        long revision=allianceState.revision();if(revision!=allianceRevision){byte[] frame=allianceState.frame();for(Session viewer:new ArrayList<>(sessions.values()))if(viewer.ready)enqueueOrRetire(viewer,frame);allianceRevision=revision;}
        for(Session viewer:new ArrayList<>(sessions.values()))if(viewer.allianceChange!=null&&viewer.allianceChange.isDone()){
            CompletableFuture<String> result=viewer.allianceChange;viewer.allianceChange=null;
            try{enqueueOrRetire(viewer,GamePackets.chat(result.join()));}catch(CompletionException failure){Throwable cause=failure.getCause();enqueueOrRetire(viewer,GamePackets.chat("Настройки фракций: "+Objects.toString(cause.getMessage(),"не удалось сохранить")));}
        }
    }
    private GameInventory.Weapon tunedWeapon(GameInventory.Weapon weapon){
        return statTuning==null||weapon==null?weapon:weapon.withProfile(statTuning.weapon(weapon.identity(),weapon.profile()));
    }
    private void tune(Session s,String verb,String text){
        try{
            var args=CommandSupport.split(text);
            var target=StatTuning.Target.CHARACTER;
            if(verb.equals("/itemstats")){
                target=StatTuning.Target.WEAPON;
                if(args.size()>1&&args.get(1).equals("armor")){
                    target=StatTuning.Target.ARMOR;
                    var normalized=new ArrayList<>(args.subList(1,args.size()));
                    normalized.set(0,"/itemstats armor");
                    args=normalized;
                }
            }
            checkTuning(s);
            s.statTuningEdit=submitTuning(s,target,tuningIdentity(s,target),List.copyOf(args));
        }catch(IllegalArgumentException error){
            enqueue(s,0,GamePackets.chat(error.getMessage()));
        }
    }
    private void checkTuning(Session s){
        if(statTuning==null)throw new IllegalArgumentException("Мод тюнинга выключен на сервере");
        if(s.statTuningEdit!=null)throw new IllegalArgumentException("Дождитесь сохранения предыдущей правки");
        if(inventories.busy(character(s)))throw new IllegalArgumentException("Дождитесь завершения операции с инвентарём");
    }
    private UUID tuningIdentity(Session s,StatTuning.Target target){
        return switch(target){
            case CHARACTER -> character(s);
            case ARMOR -> {
                UUID id=inventories.identity(character(s),1);
                if(id.equals(new UUID(0,0)))throw new IllegalArgumentException("Наденьте броню");
                yield id;
            }
            case WEAPON -> {
                UUID id=s.firearm;
                if(s.holstered||s.handOverride!=null||s.baseWeapon==null||id==null||id.equals(new UUID(0,0)))
                    throw new IllegalArgumentException("Возьмите огнестрельное оружие в руки");
                yield id;
            }
        };
    }
    private CompletableFuture<String> submitTuning(Session s,StatTuning.Target target,UUID id,List<String> args){
        if(playerRules.configuredAdministrator(character(s)))return statTuning.update(target,id,args);
        if(serverOwnerProfile==null)throw new IllegalArgumentException("Тюнинг доступен администратору мира");
        return accounts.launcherOwnsCharacter(character(s),serverOwnerProfile).thenCompose(owns->{
            if(!owns)throw new IllegalArgumentException("Тюнинг доступен администратору мира");
            return statTuning.update(target,id,args);
        });
    }
    private void receiveTuning(Session s,StatTuningPackets.Request request){
        try{
            checkTuning(s);
            UUID item=tuningIdentity(s,request.target());
            if(request.item()!=null&&!request.item().equals(item))
                throw new IllegalArgumentException("Предмет сменился. Обновите параметры");
            s.statTuningEdit=submitTuning(s,request.target(),item,request.command());
            s.statTuningRequest=request;
        }catch(IllegalArgumentException error){
            tuningReply(s,request,false,error.getMessage(),null);
        }
    }
    private void tuningReply(Session s,StatTuningPackets.Request request,boolean ok,String message,StatTuning.View view){
        if(request!=null)enqueue(s,0,StatTuningPackets.reply(new StatTuningPackets.Response(request.sequence(),ok,message,view)));
        if(request==null||request.item()!=null)enqueue(s,0,GamePackets.chat(message));
    }
    private void advanceStatTuning(){
        if(statTuning==null)return;
        boolean updated=statTuning.consumeChange();
        for(Session s:new ArrayList<>(sessions.values())){
            if(updated&&s.ready){
                var before=s.stats;
                refreshStats(s);
                var tuned=tunedWeapon(s.baseWeapon);
                if(!Objects.equals(tuned==null?null:tuned.profile(),s.weapon==null?null:s.weapon.profile()))s.weapon=tuned;
                if(!s.stats.equals(before))vitals(s);
            }
            if(s.statTuningEdit!=null&&s.statTuningEdit.isDone()){
                var result=s.statTuningEdit;
                var request=s.statTuningRequest;
                s.statTuningEdit=null;
                s.statTuningRequest=null;
                try{
                    String message=result.join();
                    StatTuning.View view=null;
                    if(request!=null){
                        var target=request.target();
                        UUID id=tuningIdentity(s,target);
                        if(request.item()!=null&&!request.item().equals(id))
                            throw new IllegalArgumentException("Правки сохранены для прежнего предмета. Обновите параметры");
                        view=statTuning.view(target,id,target==StatTuning.Target.WEAPON?s.baseWeapon.profile():null,inventories.stats(character(s)));
                    }
                    tuningReply(s,request,true,message,view);
                }catch(CompletionException error){
                    tuningReply(s,request,false,error.getCause() instanceof IllegalArgumentException invalid?invalid.getMessage():"Не удалось сохранить тюнинг мира",null);
                }catch(IllegalArgumentException error){
                    tuningReply(s,request,false,error.getMessage(),null);
                }
            }
        }
    }
    private void chat(Session s,String text){
        if(text.length()>16384)return;if(NpcEditorHooks.chat(this,s,text))return;if(NpcToolsHooks.chat(this,s,text))return;String verb=CommandSupport.verb(text);
        if(Set.of("/itemstats","/charactertune").contains(verb)){tune(s,verb,text);return;}
        if(verb.equals("/mapplayers")||verb.equals("/nearby")){
            try{
                if(verb.equals("/mapplayers"))mapPlayersCommand(s,CommandSupport.split(text));
                else nearbyCommand(s,CommandSupport.split(text));
            }catch(IllegalArgumentException error){enqueue(s,0,GamePackets.chat(error.getMessage()));}
            return;
        }
        if(verb.equals("/location")){
            try{
                String title=AccountIdentity.strip(AccountIdentity.strip(text).substring(verb.length()));
                if(title.isEmpty())enqueue(s,0,GamePackets.chat("Локация: "+locationName.current()));
                else{
                    if(!playerRules.entitled(character(s)))throw new IllegalArgumentException("Команда доступна администратору.");
                    locationNameSave=locationName.change(title);locationNameRequester=s;
                }
            }catch(IllegalArgumentException error){enqueue(s,0,GamePackets.chat(error.getMessage()));}
            return;
        }
        if(verb.equals("/mob")){
            try{if(!playerRules.entitled(character(s)))throw new IllegalArgumentException("mob_requires_admin");var words=CommandSupport.split(text);
                if(words.size()>=2&&words.size()<=4&&words.get(1).equals("kill")){
                    double radius=words.size()>2?CommandNumbers.bounded(words.get(2),1,200,"kill_radius"):40,share=words.size()>3?CommandNumbers.bounded(words.get(3),1,100,"kill_percent")/100d:50;int n=0;
                    for(var v:world.snapshot().entities())if(v.health()>0&&living.owns(v.id())&&!friendlyFighter(s,v)&&Math.hypot(v.x()-s.pos[0],v.z()-s.pos[2])<=radius){damageBot(s,v,(float)(v.maximumHealth()*share*living.toughness(v.id())),false);n++;}
                    enqueue(s,0,GamePackets.chat("Убито: "+n));return;
                }
                boolean calm=words.stream().anyMatch("calm"::equalsIgnoreCase);String look=words.stream().skip(2).filter(w->!w.equalsIgnoreCase("calm")).findFirst().orElse(null);if(words.size()<2||words.size()>4)throw new IllegalArgumentException("/mob <"+szserver.client.MobVisuals.keys().replace(", ","|")+"> [calm] [вид]");
                var self=new ZombieHorde.Target(character(s),point(s.pos),Math.max(.3,CharacterScale.height(s.posture.locomotion(),s.characterScale)-.15),true);
                enqueue(s,0,GamePackets.chat(living.spawnMob(words.get(1).toLowerCase(Locale.ROOT),self,calm,look)));}catch(IllegalArgumentException error){enqueue(s,0,GamePackets.chat(error.getMessage()));}return;
        }
        if(verb.equals("/fighter")){
            try{if(!playerRules.entitled(character(s)))throw new IllegalArgumentException("fighter_requires_admin");var words=new ArrayList<>(CommandSupport.split(text));boolean calm=words.remove("calm");
                if(words.size()<2||words.size()>4)throw new IllegalArgumentException("/fighter <"+String.join("|",fighters.factions())+"> [сколько] [метров] [calm]");
                int count=words.size()>2?(int)CommandNumbers.bounded(words.get(2),1,8,"fighter_count"):1;double away=words.size()>3?CommandNumbers.bounded(words.get(3),3,60,"fighter_distance"):15;
                enqueue(s,0,GamePackets.chat(living.spawnFighters(words.get(1).toLowerCase(Locale.ROOT),new ZombieHorde.Target(character(s),point(s.pos),1.6,true),count,away,calm)));}catch(IllegalArgumentException error){enqueue(s,0,GamePackets.chat(error.getMessage()));}return;
        }
        if(verb.equals("/rep")){
            try{var words=CommandSupport.split(text);UUID ch=character(s);
                if(words.size()==3){if(!playerRules.entitled(ch))throw new IllegalArgumentException("rep_requires_admin");if(reputation.base(words.get(1))==null)throw new IllegalArgumentException("Базы: "+String.join(", ",reputation.bases().stream().map(Reputation.Base::id).toList()));
                    reputation.set(ch,words.get(1),(int)CommandNumbers.bounded(words.get(2),0,1_000_000,"rep_points"));}
                else if(words.size()!=1)throw new IllegalArgumentException("/rep [база очки]");
                enqueue(s,0,GamePackets.chat(reputation.report(ch)));
            }catch(IllegalArgumentException error){enqueue(s,0,GamePackets.chat(error.getMessage()));}
            return;
        }
        if(verb.equals("/contracts")||verb.equals("/contract")){
            try{if(contracts==null)throw new IllegalStateException("Контракты недоступны.");var words=CommandSupport.split(text);UUID ch=character(s);
                if(words.size()==2&&words.get(1).equalsIgnoreCase("reload")){if(!playerRules.entitled(ch))throw new IllegalArgumentException("contracts_requires_admin");enqueue(s,0,GamePackets.chat(contracts.reload()));return;}
                if(words.size()==3&&words.get(1).equalsIgnoreCase("abandon")){int n=(int)CommandNumbers.bounded(words.get(2),1,10,"contract_index");var a=contracts.abandon(ch,n-1);
                    if(a!=null){if(s.trackedQuest==Contracts.questId(a.id))s.trackedQuest=-1;syncQuests(s,true);}
                    var d=a==null?null:contracts.def(a.id);enqueue(s,0,GamePackets.chat(a==null?"Нет контракта №"+n+".":"Контракт «"+(d==null?a.id:d.title())+"» отменён."));return;}
                if(words.size()!=1)throw new IllegalArgumentException("/contracts [abandon <номер>]");
                var mine=contracts.active(ch);
                if(mine.isEmpty()){enqueue(s,0,GamePackets.chat("Нет активных заданий. Они висят на досках объявлений баз (F у доски). Выполнено всего: "+contracts.completedBy(ch)));return;}
                var out=new StringBuilder("Контракты ("+mine.size()+"/"+contracts.maxActive()+"):");
                for(int i=0;i<mine.size();i++){var a=mine.get(i);var d=contracts.def(a.id);if(d==null){out.append("\n").append(i+1).append(". ").append(a.id).append(" — удалён из конфигурации");continue;}
                    out.append("\n").append(i+1).append(". «").append(d.title()).append("» — ").append(contractObjective(d,a.progress)).append(" — ").append(d.reward()).append(" ₽, ").append(a.giverName.isEmpty()?a.giver:a.giverName);}
                out.append("\nОтменить: /contracts abandon <номер>");
                enqueue(s,0,GamePackets.chat(out.toString()));
            }catch(IllegalArgumentException|IllegalStateException error){enqueue(s,0,GamePackets.chat(error.getMessage()));}
            return;
        }
        if(verb.equals("/items")){ // free item catalogue in the trade window
            try{
                if(!playerRules.entitled(character(s)))throw new IllegalArgumentException("items_requires_admin");
                var words=CommandSupport.split(text);if(words.size()!=2)throw new IllegalArgumentException("usage: /items <часть внутреннего имени: med, wpn.ak, amm.545, arm., exp., melee>");
                String want=words.get(1).toLowerCase(Locale.ROOT);var offers=new ArrayList<Traders.Offer>();
                for(var e:new TreeMap<>(economy.itemIds()).entrySet()){
                    if(!e.getKey().toLowerCase(Locale.ROOT).contains(want))continue;
                    offers.add(new Traders.Offer(e.getValue(),e.getKey().startsWith("amm.")?30:1,0,e.getKey(),offers.size()/8));if(offers.size()>=160)break;
                }
                if(offers.isEmpty())throw new IllegalArgumentException("Ничего не найдено: "+want);
                vendorCartReturn(s);var stock=new Traders.Stock("catalogue",3,List.copyOf(offers),List.of(),null,List.of());
                s.vendor=new Traders.Window(s.entity,"",stock,System.nanoTime());
                enqueue(s,0,moneyAttribute(economy.balance(character(s))));enqueue(s,0,Traders.open(s.entity,stock));
                enqueue(s,0,GamePackets.chat("Каталог: "+offers.size()+" предметов по «"+want+"», бесплатно."));
            }catch(RuntimeException error){enqueue(s,0,GamePackets.chat(String.valueOf(error.getMessage())));}
            return;
        }
        if(verb.equals("/catalog")){ // see handbookOpen
            var words=CommandSupport.split(text);
            if(!playerRules.entitled(character(s))){enqueue(s,0,GamePackets.chat("catalog_requires_admin"));return;}
            if(words.size()==2&&(words.get(1).equalsIgnoreCase("on")||words.get(1).equalsIgnoreCase("off")))s.catalogGive=words.get(1).equalsIgnoreCase("on");else s.catalogGive=!s.catalogGive;
            enqueue(s,0,GamePackets.chat(s.catalogGive?"Каталог включён: откройте справочник (меню паузы) и откройте страницу предмета — он будет выдан.":"Каталог выключен."));return;
        }
        if(verb.equals("/blocks")){ // allows block editing for this session
            var words=CommandSupport.split(text);String want=words.size()==2?words.get(1).toLowerCase(Locale.ROOT):"";
            if(!playerRules.entitled(character(s))){enqueue(s,0,GamePackets.chat("blocks_requires_admin"));return;}
            if(want.equals("on"))s.blockEditing=true;
            else if(want.equals("off")){if(administrator(s))changeMode(s,ByteBuffer.allocate(4).putInt(PlayerRules.Mode.STALKER.ordinal()).array());s.blockEditing=false;}
            enqueue(s,0,GamePackets.chat(s.blockEditing?"Изменение блоков РАЗРЕШЕНО до выхода из игры. Запретить: /blocks off":"Изменение блоков запрещено. Разрешить: /blocks on"));return;
        }
        if(verb.equals("/mode")){ // game mode switch for a client without the mode button
            var words=CommandSupport.split(text);String want=words.size()==2?words.get(1).toLowerCase(Locale.ROOT):"";
            if(!want.equals("admin")&&!want.equals("stalker")){enqueue(s,0,GamePackets.chat("usage: /mode admin | stalker (сейчас: "+s.gameplayMode.name().toLowerCase(Locale.ROOT)+")"));return;}
            if(want.equals("admin")&&!playerRules.entitled(character(s))){enqueue(s,0,GamePackets.chat("Режим администратора доступен только администраторам этого мира."));return;}
            s.menu=want.equals("admin");
            if(s.rust&&s.menu&&!s.blockEditing){ // the developer mode of this client digs with the left button
                enqueue(s,0,GamePackets.chat("Меню администратора включено: I — предметы, Shift+Alt — панель. Выключить: /mode stalker"));return;
            }
            changeMode(s,ByteBuffer.allocate(4).putInt(want.equals("admin")?PlayerRules.Mode.ADMIN.ordinal():PlayerRules.Mode.STALKER.ordinal()).array());
            enqueue(s,0,GamePackets.chat("Режим: "+s.gameplayMode.name().toLowerCase(Locale.ROOT)));return;
        }
        if(verb.equals("/balance")||verb.equals("/money")){var extra=new StringBuilder();economy.wallets(character(s)).forEach((c,v)->extra.append(", ").append(currencyLabel(c)).append(": ").append(v));enqueue(s,0,GamePackets.chat("Баланс: "+economy.balance(character(s))+" ₽"+extra));return;}
        if((verb.equals("/buy")||verb.equals("/sell"))&&!playerRules.entitled(character(s))){
            enqueue(s,0,GamePackets.chat("Эта команда доступна администратору. Для торговли обратитесь к торговцу на базе."));return;
        }
        if(verb.equals("/buy")){
            try{var words=CommandSupport.split(text);if(words.size()<2||words.size()>3)throw new IllegalArgumentException("usage: /buy <id|имя> [кол-во]");
                Integer item=economy.resolveItem(words.get(1));if(item==null)throw new IllegalArgumentException("Неизвестный предмет: "+words.get(1));
                int count=words.size()==3?CommandNumbers.bounded(words.get(2),1,10000,"buy_count"):1;
                Long cost=economy.buyCost(item,count);if(cost==null)throw new IllegalArgumentException("Этот предмет не продаётся за рубли.");long total=cost;UUID ch=character(s);
                inventories.buy(ch,Map.of(item,count),market,()->{
                    if(!playerRules.entitled(ch)||!economy.spend(ch,total))throw new IllegalArgumentException("Недостаточно рублей или прав.");
                },plan->{inventoryChanged(s,plan,()->{});market.confirm(()->enqueue(s,0,GamePackets.chat("Куплено x"+count+" за "+total+" ₽. Баланс: "+economy.balance(ch)+" ₽")));},
                    error->enqueue(s,0,GamePackets.chat("Покупка отменена: "+error)));
            }catch(IllegalArgumentException error){enqueue(s,0,GamePackets.chat(error.getMessage()));}
            return;
        }
        if(verb.equals("/sell")){
            try{var words=CommandSupport.split(text);if(words.size()<2||words.size()>3)throw new IllegalArgumentException("usage: /sell <id|имя> [кол-во]");
                Integer item=economy.resolveItem(words.get(1));if(item==null)throw new IllegalArgumentException("Неизвестный предмет: "+words.get(1));
                int count=words.size()==3?CommandNumbers.bounded(words.get(2),1,10000,"sell_count"):1;
                Long value=economy.sellValue(item,count);if(value==null)throw new IllegalArgumentException("Этот предмет не покупают за рубли.");long total=value;UUID ch=character(s);
                if(total<=0)throw new IllegalArgumentException("Выберите больше предметов. Стоимость меньше одного рубля.");
                String seller=s.grant.name();
                inventories.trade(ch,(inv,items)->TradePlans.remove(inv,Map.of(item,count),i->items.dropPolicy(i).canSellToNpc(seller)),market,()->{
                    if(!playerRules.entitled(ch))throw new IllegalArgumentException("Недостаточно прав.");
                    economy.earn(ch,total);
                },plan->{inventoryChanged(s,plan,()->{});market.confirm(()->enqueue(s,0,Wire.concat(NativeSocialPackets.currencyEarned("money",total),
                    GamePackets.chat("Продано x"+count+" за "+total+" ₽. Баланс: "+economy.balance(ch)+" ₽"))));},
                    error->enqueue(s,0,GamePackets.chat("Продажа не удалась: "+("economy_insufficient_items".equals(error)?"недостаточно доступных для продажи предметов":error))));
            }catch(IllegalArgumentException error){enqueue(s,0,GamePackets.chat(error.getMessage()));}
            return;
        }
        if(verb.equals("/econ")){ // status, reload prices, grant roubles
            try{if(!playerRules.entitled(character(s)))throw new IllegalArgumentException("econ_requires_admin");var words=CommandSupport.split(text);
                String operation=words.size()==1?"status":words.get(1).toLowerCase(Locale.ROOT);
                switch(operation){
                    case "status"->enqueue(s,0,GamePackets.chat(economy.status().toString()));
                    case "reload"->enqueue(s,0,GamePackets.chat(economy.reload(economyConfigs)));
                    case "give"->{
                        if(words.size()<3||words.size()>4)throw new IllegalArgumentException("usage: /econ give [игрок] <сумма>");
                        Session target=words.size()==4?sessions.values().stream().filter(p->p.ready&&p.grant.name().equals(words.get(2))).findFirst().orElseThrow(()->new IllegalArgumentException("econ_target_offline")):s;
                        long amount=CommandNumbers.bounded(words.get(words.size()-1),1,1_000_000_000,"econ_amount");long bal=economy.earn(character(target),amount);enqueue(target,0,NativeSocialPackets.currencyEarned("money",amount));
                        enqueue(s,0,GamePackets.chat("Выдано "+amount+" ₽ игроку "+target.grant.name()+". Баланс: "+bal+" ₽"));
                    }
                    default->throw new IllegalArgumentException("/econ status|reload|give");
                }
            }catch(IllegalArgumentException error){enqueue(s,0,GamePackets.chat(error.getMessage()));}
            return;
        }
        if(verb.equals("/trader")){ // writes living-world.json and reloads it
            try{if(!playerRules.entitled(character(s)))throw new IllegalArgumentException("Нужны права администратора.");
                var words=CommandSupport.split(text);String op=words.size()<2?"help":words.get(1).toLowerCase(Locale.ROOT);
                double px=Math.round(s.pos[0]*10)/10.0,py=Math.round(s.pos[1]*10)/10.0,pz=Math.round(s.pos[2]*10)/10.0;
                var spots=living.traders();int nearest=-1;double nd=15;
                for(int i=0;i<spots.size();i++){var t=spots.get(i);double d=Math.hypot(Math.hypot(t.at().x()-px,t.at().z()-pz),t.at().y()-py);if(d<nd){nd=d;nearest=i;}}
                final int idx=nearest;
                switch(op){
                    case "ids"->{var placed=new HashMap<String,Integer>();for(var t:spots)placed.merge(t.trader(),1,Integer::sum);
                        String filter=words.size()>2?words.get(2):"";var out=new StringBuilder("Торговцы в конфигах (× = уже расставлен):");int n=0;
                        var known=new ArrayList<String>();for(var v:Services.values())known.add(v.id);known.addAll(traders.ids());for(String id:known){if(!id.contains(filter))continue;n++;out.append(n%4==1?"\n":"   ").append(id);Integer c=placed.get(id);if(c!=null)out.append(" ×").append(c);}
                        enqueue(s,0,GamePackets.chat(out.toString()));}
                    case "place"->{if(words.size()<3)throw new IllegalArgumentException("/trader place <id> [имя]");String id=words.get(2);var service=Services.of(id);var stock=service==null?traders.stock(id):null;
                        String name=words.size()>3?String.join(" ",words.subList(3,words.size())):service==null?"Торговец":service.title;
                        String result=living.editTraders(list->{var o=new com.google.gson.JsonObject();o.addProperty("name",name);o.addProperty("trader",id);o.addProperty("x",px);o.addProperty("y",py);o.addProperty("z",pz);o.addProperty("yaw",Math.round(s.yaw));o.addProperty("preset","relaxed");list.add(o);});
                        enqueue(s,0,GamePackets.chat("Поставлен «"+name+"» ("+id+(stock==null?"":", товаров "+stock.sold().size()+", скупает "+stock.bought().size()+(stock.alliance()==null?"":", только "+Traders.allianceName(stock.alliance())))+") в "+px+" "+py+" "+pz+". "+result));}
                    case "move","remove","name","preset","pose","idle","turn"->{if(idx<0)throw new IllegalArgumentException("Рядом (15 м) нет точки торговца. /traders — список.");var spot=spots.get(idx);
                        String arg=words.size()>2?String.join(" ",words.subList(2,words.size())):"";
                        if((op.equals("name")||op.equals("preset"))&&arg.isBlank())throw new IllegalArgumentException("/trader "+op+" <значение>");
                        String result=living.editTraders(list->{var o=list.get(idx).getAsJsonObject();
                            switch(op){case "move"->{o.addProperty("x",px);o.addProperty("y",py);o.addProperty("z",pz);o.addProperty("yaw",Math.round(s.yaw));}
                                case "remove"->list.remove(idx);
                                case "pose","idle"->{if(arg.isBlank()||arg.equals("off"))o.remove(op);else o.addProperty(op,arg);}
                                case "turn"->{if(arg.equals("off"))o.remove("yaw");else o.addProperty("yaw",arg.isBlank()?Math.round(s.yaw):CommandNumbers.bounded(arg,-360,360,"yaw"));}
                                case "name"->o.addProperty("name",arg);
                                default->o.addProperty("preset",arg);}});
                        enqueue(s,0,GamePackets.chat(switch(op){case "move"->"«"+spot.name()+"» перенесён сюда.";case "remove"->"«"+spot.name()+"» убран.";case "pose","idle"->"«"+spot.name()+"»: поза "+(arg.isBlank()?"off":arg)+".";case "turn"->"«"+spot.name()+"» повёрнут.";case "name"->"«"+spot.name()+"» теперь «"+arg+"».";default->"«"+spot.name()+"»: облик "+arg+".";}+" "+result));}
                    default->enqueue(s,0,GamePackets.chat("/trader ids [фильтр] — все торговцы из конфигов\n/trader place <id> [имя] — поставить здесь\n/trader move | remove — ближайшего (15 м)\n/trader name <имя> | preset <облик> — ближайшему\n/trader pose <библиотека:анимация>|off — на точной высоте (сидит)\n/trader idle <библиотека:анимация>|off — стоит на полу; несколько анимаций через |\n/trader turn [градусы]|off — направление"));
                }
            }catch(IllegalArgumentException|IllegalStateException error){enqueue(s,0,GamePackets.chat(error.getMessage()));}
            return;
        }
        if(verb.equals("/infection")){
            if(hazards==null){enqueue(s,0,GamePackets.chat("Заражения недоступны."));return;}
            String arg=text.trim().contains(" ")?text.trim().substring(text.trim().indexOf(' ')+1).trim():"";
            if(!arg.isEmpty()){if(!playerRules.entitled(character(s))){enqueue(s,0,GamePackets.chat("Нужны права администратора."));return;}
                try{if(arg.equals("on")||arg.equals("off"))hazards.set(arg.equals("on"),hazards.factor());else hazards.set(hazards.enabled(),Float.parseFloat(arg.replace(',','.')));}catch(IllegalArgumentException invalid){enqueue(s,0,GamePackets.chat("/infection [on|off|<множитель 0-10>]"));return;}}
            var line=new StringBuilder("Заражения: "+(hazards.enabled()?"вкл":"выкл")+", сила ×"+hazards.factor()+", зон рядом "+s.hazardZones.size());
            for(var p:sicknessRules.profiles()){var h=s.hazard.get(p.id());var st=s.sickness.states().get(p.kind());if(h==null&&st==null)continue;line.append("\n").append(p.id()).append(": ").append(h==null?"вне зоны":String.format(Locale.ROOT,"уровень %d, +%.1f/с",h.level(),p.protectedDose(h.strength(),s.stats.getOrDefault(p.protection(),0f),h.level())*20)).append(String.format(Locale.ROOT,", накоплено %.0f, защита %.0f",st==null?0:st.power(),s.stats.getOrDefault(p.protection(),0f)));}
            enqueue(s,0,GamePackets.chat(line.toString()));return;
        }
        if(verb.equals("/loot")){ // drop tables at this position
            enqueue(s,0,GamePackets.chat(worldLoot==null?"Трофеи недоступны.":worldLoot.describe(s.pos[0],s.pos[2])));return;
        }
        if(verb.equals("/tree")){
            if(!playerRules.entitled(character(s))){enqueue(s,0,GamePackets.chat("Нужны права администратора."));return;}
            var words=CommandSupport.split(text);
            enqueue(s,0,GamePackets.chat(newYearTree==null?"Ёлочки нет.":newYearTree.command(s,words.subList(1,words.size()).toArray(String[]::new))));return;
        }
        if(verb.equals("/grinch")){ // where the gift thief is; "next" sends him on
            if(!playerRules.entitled(character(s))){enqueue(s,0,GamePackets.chat("Нужны права администратора."));return;}
            if(grinch==null){enqueue(s,0,GamePackets.chat("Новогоднее событие выключено."));return;}
            long wall=System.currentTimeMillis();if(text.trim().endsWith(" next"))grinch.next(wall);for(String line:grinch.describe(wall))enqueue(s,0,GamePackets.chat(line));return;
        }
        if(verb.equals("/gifts")){
            if(!playerRules.entitled(character(s))){enqueue(s,0,GamePackets.chat("Нужны права администратора."));return;}
            if(newYear==null){enqueue(s,0,GamePackets.chat("Подарков нет."));return;}
            var line=new StringBuilder("Подарки и припасы на земле: ").append(newYear.all().size());double x=s.pos[0],z=s.pos[2];
            newYear.all().stream().sorted(Comparator.comparingDouble(g->Math.hypot(g.x()-x,g.z()-z))).limit(6).forEach(g->line.append(String.format(Locale.ROOT,"\n%s: %d м, /tp %.1f %.1f %.1f",g.asset(),Math.round(Math.hypot(g.x()-x,g.z()-z)),g.x(),g.y()+1,g.z())));
            enqueue(s,0,GamePackets.chat(line.toString()));return;
        }
        if(verb.equals("/signals")){
            if(!playerRules.entitled(character(s))){enqueue(s,0,GamePackets.chat("Нужны права администратора."));return;}
            if(signals==null){enqueue(s,0,GamePackets.chat("Сигналы недоступны. "+signalError));return;}
            var line=new StringBuilder("Ближайшие сигналы:");
            for(var p:signals.around(s.pos[0],s.pos[2]).stream().limit(6).toList())line.append(String.format(Locale.ROOT,"\n%s, %s: %d м, /tp %.1f %.1f %.1f",p.name(),p.kind().equals("dig")?"прикоп":"ящик",Math.round(Math.hypot(p.x()-s.pos[0],p.z()-s.pos[2])),p.x(),p.y()+1,p.z()));
            enqueue(s,0,GamePackets.chat(line.toString()));return;
        }
        if(verb.equals("/artefacts")){
            if(!playerRules.entitled(character(s))){enqueue(s,0,GamePackets.chat("Нужны права администратора."));return;}
            if(artefacts==null){enqueue(s,0,GamePackets.chat("Артефакты ещё не готовы."));return;}
            long clock=System.currentTimeMillis();java.util.function.ToDoubleFunction<szserver.world.WorldItems.Body> away=b->Math.sqrt(Math.pow(b.position.x()-s.pos[0],2)+Math.pow(b.position.y()-s.pos[1],2)+Math.pow(b.position.z()-s.pos[2],2));
            var lying=worldItems.all().stream().filter(b->!b.expiring&&!b.claiming&&Set.of("artefakt","ravent/multiset_artefact").contains(inventories.catalog().get(b.item.stack().id()).type())&&away.applyAsDouble(b)<=400).sorted(Comparator.comparingDouble(away)).toList();
            var soon=artefacts.coming(s.pos[0],s.pos[1],s.pos[2],400,clock);
            var line=new StringBuilder("Артефакты ближе 400 м: лежат "+lying.size()+", ещё появятся "+soon.size());
            for(var b:lying.subList(0,Math.min(5,lying.size())))line.append(String.format(Locale.ROOT,"\n%s, %.0f м: /tp %.1f %.1f %.1f",economy.itemName(b.item.stack().id()),away.applyAsDouble(b),b.position.x(),b.position.y()+1,b.position.z()));
            for(var f:soon.subList(0,Math.min(3,soon.size())))line.append(String.format(Locale.ROOT,"\nчерез %d с %s (%s): /tp %.1f %.1f %.1f",(f.at()-clock)/1000,economy.itemName(f.item()),Artefacts.QUALITIES.get(f.quality()),f.spot().x(),f.spot().y()+1,f.spot().z()));
            enqueue(s,0,GamePackets.chat(line.toString()));return;
        }
        if(verb.equals("/traders")){
            var list=new ArrayList<>(living.traders());double x=s.pos[0],z=s.pos[2];list.sort(Comparator.comparingDouble(t->Math.hypot(t.at().x()-x,t.at().z()-z)));
            enqueue(s,0,GamePackets.chat("Ближайшие торговцы (E или /trade рядом — торговля):"));
            for(var t:list.subList(0,Math.min(6,list.size())))enqueue(s,0,GamePackets.chat(t.name()+" — "+Math.round(Math.hypot(t.at().x()-x,t.at().z()-z))+" м   /tp "+Math.round(t.at().x())+" "+Math.round(t.at().y()+1)+" "+Math.round(t.at().z())));
            return;
        }
        if(verb.equals("/camps")){ // nearest dens and patrols
            var lines=living.nearestCamps(s.pos[0],s.pos[2],System.nanoTime());enqueue(s,0,GamePackets.chat(lines.isEmpty()?"Логова не настроены (camps.json).":"Ближайшие логова и стоянки:"));
            for(String line:lines)enqueue(s,0,GamePackets.chat(line));return;
        }
        if(verb.equals("/trade")){ // opens the nearest trader's window
            World.View best=null;int bestEntity=0;double bestDistance=6;
            for(World.View bot:world.snapshot().entities()){Integer entity=botEntities.get(botKey(bot));if(entity==null||!s.bots.contains(botKey(bot))||bot.health()<=0||living.traderOf(bot.id())==null)continue;
                double d=Math.hypot(Math.hypot(bot.x()-s.pos[0],bot.z()-s.pos[2]),bot.y()-s.pos[1]);if(d<bestDistance){bestDistance=d;best=bot;bestEntity=entity;}}
            if(best==null){enqueue(s,0,GamePackets.chat("Рядом нет торговца (подойдите ближе 6 м). /traders — список."));return;}
            openTrader(s,best,bestEntity);return;
        }
        if(verb.equals("/mail")){ // letter from the system: roubles and text only
            var words=CommandSupport.split(text);if(!playerRules.entitled(character(s))){enqueue(s,0,GamePackets.chat("mail_requires_admin"));return;}
            try{var to=post.person(words.get(1));if(to==null){enqueue(s,0,GamePackets.chat("Нет такого игрока: "+words.get(1)));return;}long money=Math.max(0,Math.min(1_000_000_000L,Long.parseLong(words.get(2))));
                if(!market.available()){enqueue(s,0,GamePackets.chat("Дождитесь сохранения сделки."));return;}
                var sent=post.send(null,"",to.getKey(),to.getValue(),MailPackets.OTHER,"Сообщение администрации",
                    String.join(" ",words.subList(3,words.size())),money,List.of(),System.currentTimeMillis());
                market.confirm(()->{
                    notifyMail(sent);
                    if (sessions.get(s.address)==s) enqueue(s,0,GamePackets.chat("Письмо отправлено: "+sent.toName));
                });
            }catch(RuntimeException bad){enqueue(s,0,GamePackets.chat("/mail <игрок> <рубли> <текст>"));}return;
        }
        if(verb.equals("/condition")){ // sets the wear of the worn gear
            var words=CommandSupport.split(text);if(!playerRules.entitled(character(s))){enqueue(s,0,GamePackets.chat("condition_requires_admin"));return;}
            double left;try{left=Math.max(0,Math.min(100,Double.parseDouble(words.get(1))));}catch(RuntimeException bad){enqueue(s,0,GamePackets.chat("/condition <0-100>"));return;}
            inventories.edit(character(s),(inv,items)->care.set(inv,items,left),plan->inventoryChanged(s,plan,()->enqueue(s,0,GamePackets.chat("Прочность надетого снаряжения: "+left+" %"))),error->enqueue(s,0,GamePackets.chat("Не получилось: "+error)));return;
        }
        if(verb.equals("/recordings")){ // dialog recordings of the nearest NPC
            if(!playerRules.entitled(character(s))){enqueue(s,0,GamePackets.chat("recordings_requires_admin"));return;}
            World.View near=null;double best=8;for(World.View v:world.snapshot().entities()){String t=living.traderOf(v.id());double d=t==null?99:Math.hypot(v.x()-s.pos[0],v.z()-s.pos[2]);if(d<best&&botEntities.containsKey(botKey(v))){best=d;near=v;}}
            if(near==null){enqueue(s,0,GamePackets.chat("Рядом нет торговца."));return;}
            var who=dialogues.person(living.traderOf(near.id()),near.x(),near.z());if(who.recordings().isEmpty()){enqueue(s,0,GamePackets.chat("Для этого персонажа записей нет."));return;}
            s.dialogEntity=botEntities.get(botKey(near));s.dialogBot=near.id();s.dialogTrader=living.traderOf(near.id());s.dialogSpeaker=speaker(near,s.dialogEntity);s.dialogPerson=who;s.dialogRecording=0;showRecording(s,false);return;
        }
        if(verb.equals("/sounds")){
            var words=CommandSupport.split(text);if(!playerRules.entitled(character(s))){enqueue(s,0,GamePackets.chat("sounds_requires_admin"));return;}
            String op=words.size()<2?"":words.get(1).toLowerCase(Locale.ROOT);enqueue(s,0,GamePackets.chat(switch(op){case ""->baseSounds.near(s.pos[0],s.pos[2]);case "reload"->baseSounds.reload();case "remove"->baseSounds.remove(s.pos[0],s.pos[2]);
                case "add"->words.size()==3?baseSounds.add(words.get(2),s.pos[0],s.pos[1]+1.5,s.pos[2]):"/sounds add <группа>";default->"/sounds [add <группа>|remove|reload]";}));return;
        }
        if(verb.equals("/life")){
            try{if(!playerRules.entitled(character(s)))throw new IllegalArgumentException("life_requires_admin");var words=CommandSupport.split(text);if(words.size()>2)throw new IllegalArgumentException("/life on|off|status|reload");String operation=words.size()==1?"status":words.get(1).toLowerCase(Locale.ROOT);String reply=switch(operation){case "on"->living.enable(true);case "off"->living.enable(false);case "reload"->living.reload();case "status"->living.status().toString();default->throw new IllegalArgumentException("/life on|off|status|reload");};enqueue(s,0,GamePackets.chat(reply));}catch(IllegalArgumentException error){enqueue(s,0,GamePackets.chat(error.getMessage()));}return;
        }
        if(verb.equals("/zombies")){
            try{if(!playerRules.entitled(character(s)))throw new IllegalArgumentException("zombies_requires_admin");var words=CommandSupport.split(text);if(words.size()>2)throw new IllegalArgumentException("/zombies start|stop|status");String operation=words.size()==1?"start":words.get(1).toLowerCase(Locale.ROOT);String reply=switch(operation){case "start"->zombies.start(character(s));case "stop"->zombies.stop();case "status"->zombies.status().toString();default->throw new IllegalArgumentException("/zombies start|stop|status");};enqueue(s,0,GamePackets.chat(reply));}catch(IllegalArgumentException error){enqueue(s,0,GamePackets.chat(error.getMessage()));}return;
        }
        if(commandRuntime(s,text))return;
        if(verb.equals("/friendlyfire")){
            try{
                if(s.allianceChange!=null)throw new IllegalArgumentException("Предыдущая команда фракций ещё выполняется");
                UUID character=character(s);
                if(playerRules.configuredAdministrator(character))s.allianceChange=AllianceCommands.friendlyFire(allianceState,text);
                else if(serverOwnerProfile!=null)s.allianceChange=accounts.launcherOwnsCharacter(character,serverOwnerProfile).thenCompose(owns->{
                    if(!owns)throw new IllegalArgumentException("Команда доступна администратору");
                    return AllianceCommands.friendlyFire(allianceState,text);
                });
                else throw new IllegalArgumentException("Команда доступна администратору");
            }catch(IllegalArgumentException error){enqueueOrRetire(s,GamePackets.chat(error.getMessage()));}
            return;
        }
        if(verb.equals("/alliance")||verb.equals("/фракции")){
            try{
                if(!playerRules.entitled(character(s)))throw new IllegalArgumentException("Команда доступна администратору");
                if(s.allianceChange!=null)throw new IllegalArgumentException("Предыдущая команда фракций ещё выполняется");
                s.allianceChange=AllianceCommands.execute(allianceState,text);
            }catch(IllegalArgumentException error){enqueueOrRetire(s,GamePackets.chat(error.getMessage()));}
            return;
        }
        if(verb.equals("/drone")){try{if(CommandSupport.split(text).size()!=1)throw new IllegalArgumentException("usage_drone");toggleFpv(s);}catch(IllegalArgumentException error){enqueueOrRetire(s,GamePackets.chat(error.getMessage()));}return;}
        if(ChunkDistanceCommands.matches(text)){try{int distance=ChunkDistanceCommands.parse(text),previous=s.window.radius();if(s.window.distance(distance)){s.windowEpoch++;pruneChunkWindow(s);}enqueue(s,0,szserver.client.ChunkDistancePackets.frame(distance));enqueue(s,0,GamePackets.chat("Дальность чанков: "+previous+" -> "+distance));}catch(IllegalArgumentException error){enqueue(s,0,GamePackets.chat(error.getMessage()));}return;}
        if(InventoryCommand.matches(text)){try{InventoryCommand request=InventoryCommand.parse(text);inventories.remove(character(s),request,s.pos.clone(),plan->inventoryChanged(s,plan,()->enqueue(s,0,GamePackets.chat(request.operation().equals("drop")?"Предмет выброшен ("+plan.moved()+" шт.)":"Предмет удалён ("+plan.moved()+" шт.)"))),error->enqueue(s,0,GamePackets.chat(error)));}catch(IllegalArgumentException error){enqueue(s,0,GamePackets.chat(error.getMessage()));}return;}
        if(verb.equals("/overload")){
            var args=CommandSupport.split(text);
            if(args.size()==1){enqueueOrRetire(s,GamePackets.chat(s.overloadDisabled?"Перегруз выключен":"Перегруз включён"));return;}
            if(args.size()!=2||!Set.of("on","off").contains(args.get(1))){enqueueOrRetire(s,GamePackets.chat("/overload on|off"));return;}
            boolean disabled=args.get(1).equals("off");
            var changed=new JsonObject();changed.addProperty("overloadDisabled",disabled);
            inventories.mutate(character(s),before->before.replace(Map.of(),0),changed,plan->{
                s.overloadDisabled=disabled;s.measured=null;s.nextWeigh=0;
                enqueueOrRetire(s,GamePackets.chat(disabled?"Перегруз выключен":"Перегруз включён"));
            },error->enqueueOrRetire(s,GamePackets.chat(error)));return;
        }
        if(verb.equals("/newyear")){
            var args=CommandSupport.split(text);
            if(args.size()==1){enqueueOrRetire(s,GamePackets.chat("Новогоднее событие "+(regions!=null&&regions.newYear()?"идёт.":"выключено.")));return;}
            if(!playerRules.entitled(character(s))){enqueueOrRetire(s,GamePackets.chat("Команда доступна администратору"));return;}
            String choice=args.get(1);if(args.size()!=2||!Set.of("on","off","auto").contains(choice)){enqueueOrRetire(s,GamePackets.chat("/newyear on|off|auto"));return;}
            String failed=emissions.newYear(choice);if(!failed.isEmpty()){enqueueOrRetire(s,GamePackets.chat(failed));return;}
            // storms and deliveries need the snow
            if(storm!=null){storm.winter=choice.equals("on")?"on":"auto";storm.save();setWinter(storm.winterNow(System.currentTimeMillis()));}
            enqueueOrRetire(s,GamePackets.chat("Новогоднее событие: "+switch(choice){case "on"->"включено всегда";case "off"->"выключено";default->"по календарю, декабрь и январь";}+". Украшения и подарки изменятся после перезапуска сервера."));return;
        }
        if(verb.equals("/winter")){
            var args=CommandSupport.split(text);
            if(args.size()==1){enqueueOrRetire(s,GamePackets.chat((winter?"Зима включена":"Зима выключена")+(storm!=null&&storm.winter.equals("auto")?" (по календарю)":"")));return;}
            if(!playerRules.entitled(character(s))){enqueueOrRetire(s,GamePackets.chat("Команда доступна администратору"));return;}
            if(args.size()!=2||!Set.of("on","off","auto").contains(args.get(1))){enqueueOrRetire(s,GamePackets.chat("/winter on|off|auto"));return;}
            if(storm==null)setWinter(args.get(1).equals("on"));
            else{storm.winter=args.get(1);storm.save();setWinter(storm.winterNow(System.currentTimeMillis()));}
            enqueueOrRetire(s,GamePackets.chat(winter?"Зима включена":"Зима выключена"));return;
        }
        if(verb.equals("/notify")){
            try{if(!playerRules.entitled(character(s)))throw new IllegalArgumentException("Команда доступна администратору");
                Notices.Request request=Notices.parse(text);int sent=notifyPlayers(request.player(),request.notice());
                enqueueOrRetire(s,GamePackets.chat("Уведомление отправлено: "+sent+" игрок(ов)."));
            }catch(IllegalArgumentException error){enqueueOrRetire(s,GamePackets.chat(error.getMessage()));}
            return;
        }
        if(verb.equals("/storm")){
            try{
                if(!playerRules.entitled(character(s)))throw new IllegalArgumentException("Команда доступна администратору");
                if(storm==null)throw new IllegalArgumentException("В данных игры нет снежной бури.");
                var words=CommandSupport.split(text);long now=System.currentTimeMillis();String word=words.size()>1?words.get(1):"start";
                switch(word){
                    case "status"->enqueueOrRetire(s,GamePackets.chat("Снежная буря: "+(storm.active()?"идёт ("+storm.phase()+")":storm.scheduled(now)?"через "+Math.max(0,Math.round((storm.nextStart-now)/60_000.0))+" мин":"не запланирована")
                        +", расписание "+(storm.enabled?"вкл":"выкл")+", зима "+(winter?"вкл":"выкл")+"."));
                    case "on","off"->{storm.automatic(word.equals("on"),now,nextEmission());enqueueOrRetire(s,GamePackets.chat("Расписание бурь "+(storm.enabled?"включено":"выключено")+"."));}
                    case "stop"->{if(storm.active()){storm.end(now,nextEmission());publishStorm();}enqueueOrRetire(s,GamePackets.chat("Буря закончилась"));}
                    case "in","start"->{
                        if(storm.active()||ejection.active())throw new IllegalArgumentException(storm.active()?"Буря уже идёт.":"Дождитесь окончания выброса.");
                        if(!winter)throw new IllegalArgumentException("Сначала включите зиму: /winter on");
                        if(word.equals("start")){storm.begin(now);publishStorm();enqueueOrRetire(s,GamePackets.chat("Буря началась"));return;}
                        int minutes=words.size()==3?Integer.parseInt(words.get(2)):0;if(minutes<1||minutes>1440)throw new IllegalArgumentException("/storm in <1-1440>");
                        storm.setNext(now+minutes*60_000L);enqueueOrRetire(s,GamePackets.chat("Буря через "+minutes+" мин."));
                    }
                    case "event"->{
                        if(stormEvents==null)throw new IllegalArgumentException("Событий бури в этой сборке нет.");if(!storm.active()||storm.phase()!=Snowstorm.Phase.ACTIVE)throw new IllegalArgumentException("События идут только в разгар бури: /storm start");
                        StormEvents.Kind kind;try{kind=StormEvents.Kind.valueOf(words.get(2).toUpperCase(Locale.ROOT));}catch(RuntimeException unknown){throw new IllegalArgumentException("/storm event <zombie|boss|rescue|heater|ice>");}
                        var place=stormEvents.force(kind,point(s.pos),now);if(place==null)throw new IllegalArgumentException("Такого места нет.");
                        enqueueOrRetire(s,GamePackets.chat(StormEvents.title(kind)+": /tp "+Math.round(place.at().x())+" "+Math.round(place.at().y()+1)+" "+Math.round(place.at().z())));
                    }
                    default->throw new IllegalArgumentException("/storm [status|on|off|stop|in <минуты>|event <вид>]");
                }
            }catch(IllegalArgumentException error){enqueueOrRetire(s,GamePackets.chat(error.getMessage()));}
            return;
        }
        if(verb.equals("/ejection")){
            try{
                if(!playerRules.entitled(character(s)))throw new IllegalArgumentException("Команда доступна администратору");
                var words=CommandSupport.split(text);long now=System.currentTimeMillis();
                if(words.size()==2&&words.get(1).equals("status")){
                    var st=emissions.status(ejection,now);
                    String state=ejection.active()?"идёт ("+ejection.phase().name()+")":!emissions.scheduled()?"не запланирован":
                        "следующий через "+Math.max(0,Math.round((emissions.nextStart-now)/60_000.0))+" мин";
                    enqueueOrRetire(s,GamePackets.chat("Выброс: "+state+", расписание "+(emissions.enabled?"вкл":"выкл")+", интервал "+st.get("gapMinutes")+" мин."));
                    return;
                }
                if(words.size()==3&&words.get(1).equals("in")){
                    if(ejection.active())throw new IllegalArgumentException("Дождитесь окончания выброса.");
                    int minutes=Integer.parseInt(words.get(2));
                    if(minutes<1||minutes>1440)throw new IllegalArgumentException("/ejection in <1-1440>");
                    emissions.setNext(now+minutes*60_000L);
                    enqueueOrRetire(s,GamePackets.chat("Следующий выброс через "+minutes+" мин."+
                        (emissions.error.isEmpty()?"":" Сохранить время на диск не удалось.")));
                    return;
                }
                if(words.size()==2&&(words.get(1).equals("on")||words.get(1).equals("off"))){
                    emissions.automatic(words.get(1).equals("on"),now);
                    enqueueOrRetire(s,GamePackets.chat("Расписание выбросов "+(emissions.enabled?"включено":"выключено")+"."+
                        (emissions.error.isEmpty()?"":" Сохранить расписание на диск не удалось.")));
                    return;
                }
                if(words.size()!=1)throw new IllegalArgumentException("/ejection [status|on|off|in <минуты>]");
                startEmission(now);
                enqueueOrRetire(s,GamePackets.chat("Выброс начался"));
            }catch(IllegalArgumentException error){enqueueOrRetire(s,GamePackets.chat(error.getMessage()));}
            return;
        }
        if(EnvironmentCommands.matches(text)){try{if(!playerRules.entitled(character(s)))throw new IllegalArgumentException("environment_requires_admin");if(s.environmentSave!=null)throw new IllegalArgumentException("environment_command_pending");EnvironmentCommands.Request request=EnvironmentCommands.parse(text);s.weatherCommand=request.weather()!=null;s.environmentSave=environment.update(request);}catch(IllegalArgumentException error){enqueue(s,0,GamePackets.chat(error.getMessage()));}return;}
        String teleportVerb=verb;
        if(teleportVerb.equals("/tp")){try{teleport(s,TeleportCommands.parse(text),"Телепортация выполнена.");}catch(IllegalArgumentException error){enqueue(s,0,GamePackets.chat(error.getMessage()));}return;}
        if(teleportVerb.equals("/warp")){try{TeleportCommands.Warp request=TeleportCommands.warp(text);if(s.warpRead!=null||s.warpSave!=null)throw new IllegalArgumentException("warp_busy");if(request.operation().equals("teleport")){s.warpRead=warps.query(request.name());s.warpReadName=request.name();s.warpReadLife=s.life;}else{if(!playerRules.entitled(character(s)))throw new IllegalArgumentException("warp_requires_admin");if(s.warpSave!=null)throw new IllegalArgumentException("warp_busy");s.warpSave=request.operation().equals("delete")?warps.delete(request.name()):warps.set(request.name(),request.position());s.warpReply=request.operation().equals("delete")?"Варп "+request.name()+" удалён.":"Варп "+request.name()+" сохранён.";}}catch(IllegalArgumentException error){enqueue(s,0,GamePackets.chat(error.getMessage()));}return;}
        if(WorldEditChat.matches(text)){enqueue(s,0,GamePackets.chat(s.editor.accept(text,point(s.pos),playerRules.editor(character(s),worldEditors),commands)));return;}
        if(verb.equals("/spawn")){
            try{if(s.requestedSpawn!=null||s.spawnSave!=null)throw new IllegalArgumentException("Сохранение спавна уже выполняется.");if(s.hp<=0||s.respawning)throw new IllegalArgumentException("Спавн задаётся живым персонажем.");PlayerCommands.Spawn spawn=PlayerCommands.spawn(text);s.spawnScope=spawn.global()?null:character(s);if(spawn.global()&&!playerRules.entitled(character(s)))throw new IllegalArgumentException("global_spawn_requires_admin");World.Vec target=spawn.position()==null?point(s.pos):spawn.position();
                s.requestedSpawn=CharacterLocations.valid(target);s.spawnDeadline=System.nanoTime()+3_000_000_000L;s.nextSpawnCheck=0;
            }catch(IllegalArgumentException error){enqueue(s,0,GamePackets.chat(error.getMessage()));}return;
        }
        if(verb.equals("/fraction")){
            try{changeFaction(s,PlayerCommands.faction(text));}catch(IllegalArgumentException error){enqueue(s,0,GamePackets.chat(error.getMessage()));}return;
        }
        if(verb.equals("/loadout")){
            try{PlayerCommands.Loadout request=PlayerCommands.loadout(text);if(request.operation().equals("list")){JsonObject progress=inventories.gameplay(character(s));String names=progress.has("loadouts")?String.join(", ",new TreeSet<>(progress.getAsJsonObject("loadouts").keySet())):"";enqueue(s,0,GamePackets.chat("Комплекты: "+names));return;}
                inventories.loadout(character(s),request.operation(),request.name(),plan->inventoryChanged(s,plan,()->enqueue(s,0,GamePackets.chat("Комплект: "+request.name()))),error->enqueue(s,0,GamePackets.chat(error)));}catch(IllegalArgumentException error){enqueue(s,0,GamePackets.chat(error.getMessage()));}return;
        }
        if(Set.of("/medkit","/medicine","/heal").contains(verb)){try{Integer selectedSlot=PlayerCommands.medicine(text);medicine(s,selectedSlot==null?null:new Inventory.Address(1,0,selectedSlot));}catch(IllegalArgumentException error){enqueue(s,0,GamePackets.chat(error.getMessage()));}return;}
        if(Set.of("/gif","/give").contains(verb)||AccountIdentity.strip(text).startsWith("/{")){
            long started=System.nanoTime();
            try{if(!playerRules.entitled(character(s)))throw new IllegalArgumentException("give_requires_admin");GiveCommand command=GiveCommand.parse(text);Session target=(command.target().equals("self")||command.target().equals("me")||command.target().equals(s.grant.name()))?s:sessions.values().stream().filter(p->p.ready&&p.grant.name().equals(command.target())).findFirst().orElseThrow(()->new IllegalArgumentException("give_target_offline"));
                inventories.give(character(target),command.factory(),command.count(),command.metadata(),command.tags(),plan->{
                    long applied=System.nanoTime();
                    inventoryChanged(target,plan,()->{enqueue(s,0,GamePackets.chat("Выдано: "+plan.moved()));giveTiming.record("command",started,started,applied,System.nanoTime(),true);});
                },error->{long applied=System.nanoTime();enqueue(s,0,GamePackets.chat(error));giveTiming.record("command",started,started,applied,System.nanoTime(),false);});
            }catch(RuntimeException error){enqueue(s,0,GamePackets.chat(Objects.toString(error.getMessage(),"give_failed")));}return;
        }
        if(Set.of("/storage","/stash").contains(verb)){try{var storage=PlayerCommands.storage(text);if(storage.operation().equals("open")){boolean opened=openStorage(s,0,true);enqueue(s,0,GamePackets.chat(opened?"Персональный склад открыт.":"Склад недоступен."));}else enqueue(s,0,GamePackets.chat("Склад перемещается штатным drag-and-drop в инвентаре."));}catch(IllegalArgumentException error){enqueue(s,0,GamePackets.chat(error.getMessage()));}return;}
        enqueue(s,0,GamePackets.chat(ChatPackets.unknown(verb)));
    }
    private static double distance(double[] a,double[] b){double n=0;for(int i=0;i<3;i++)n+=(a[i]-b[i])*(a[i]-b[i]);return Math.sqrt(n);}
    private void nativeEcho(Session s,byte[] body)throws IOException{
        CreativeGiveHooks.echo(this,s,body);
        var echo=NativeAdminPackets.echo(body);byte[] raw=echo.stack();s.creativeHints.remove(echo.slot());
        if(raw==null)return;
        // This is a creative-view hint only. It never creates, replaces or edits a server item.
        for(var entry:inventory(s).items().entrySet())if(entry.getKey().aggregate()<2&&Arrays.equals(raw,InventoryPackets.stack(entry.getValue()))){s.creativeHints.put(echo.slot(),entry.getValue().id());nativeAdminEchoes++;return;}
    }
    private Session nativeGiveTarget(Session s,String requested){
        String name=requested.trim();if(name.isEmpty()||name.equals("self")||name.equals("me")||name.equals(s.grant.name()))return s;
        return sessions.values().stream().filter(p->p.ready&&p.grant.name().equals(name)).findFirst().orElseThrow(()->new IllegalArgumentException("give_target_offline"));
    }
    private void nativeGive(Session s,NativeAdminPackets.Give give){
        try{if(!playerRules.entitled(character(s)))throw new IllegalArgumentException("give_requires_admin");Session target=nativeGiveTarget(s,give.target());
            queueNativeGrant(s,new NativeGrant(target,give,null,null,s.life,System.nanoTime(),give.config().length));
        }catch(IllegalArgumentException error){denyNativeGrant(s,error.getMessage());}
    }
    private void nativeAmmo(Session s,byte[] body)throws IOException{
        if(CreativeGiveHooks.ammo(this,s,body))return;
        if(body.length!=0)throw new IOException("admin_ammo_body");
        try{if(!playerRules.entitled(character(s)))throw new IllegalArgumentException("give_requires_admin");
            Inventory.Address selected=s.adminSelected;
            if(selected==null){Integer hint=s.creativeHints.get(s.creativeSelected);if(hint!=null)selected=inventory(s).items().entrySet().stream().filter(e->e.getKey().aggregate()<2&&e.getValue().id()==hint).map(Map.Entry::getKey).findFirst().orElse(null);}
            if(selected==null)selected=new Inventory.Address(0,s.handContainer,0);ItemStack weapon=inventory(s).at(selected);
            if(weapon==null||!inventories.firearm(weapon.id()))throw new IllegalArgumentException("admin_ammo_weapon_missing");
            queueNativeGrant(s,new NativeGrant(s,null,selected,weapon,s.life,System.nanoTime(),0));
        }catch(IllegalArgumentException error){denyNativeGrant(s,error.getMessage());}
    }
    private void queueNativeGrant(Session s,NativeGrant request){
        if(s.nativeGrants.size()>=32||s.nativeGrantBytes+request.bytes()>262144)throw new IllegalArgumentException("admin_give_queue_full");
        s.nativeGrants.addLast(request);s.nativeGrantBytes+=request.bytes();advanceNativeGrants(s);
    }
    private void denyNativeGrant(Session s,String error){nativeAdminDenied++;enqueueOrRetire(s,GamePackets.chat(error));}
    private void advanceNativeGrants(Session s){
        if(s.nativeGrantPending||s.nativeGrants.isEmpty())return;NativeGrant request=s.nativeGrants.peekFirst();Session target=request.target();
        String denial=null;if(!playerRules.entitled(character(s)))denial="give_requires_admin";
        else if(s.life!=request.life()||s.hp<=0||s.respawning||s.teleport!=null||System.nanoTime()-request.queuedAt()>10_000_000_000L)denial="admin_give_request_expired";
        else if(sessions.get(target.address)!=target||!target.ready)denial="give_target_offline";
        if(denial==null&&inventories.busy(character(target)))return;
        long started=System.nanoTime();
        s.nativeGrants.removeFirst();s.nativeGrantBytes-=request.bytes();if(denial!=null){denyNativeGrant(s,denial);giveTiming.record("editor",request.queuedAt(),started,started,System.nanoTime(),false);return;}
        s.nativeGrantPending=true;
        java.util.function.Consumer<Inventory.Plan> success=plan->{long applied=System.nanoTime();nativeAdminAccepted++;inventoryChanged(target,plan,()->{});s.nativeGrantPending=false;
            enqueueOrRetire(s,GamePackets.chat((request.give()!=null&&request.give().destination()==3?"admin_ground_spawned: ":"admin_granted: ")+plan.moved()));
            if(target!=s&&request.give()!=null&&request.give().notifyTarget())enqueueOrRetire(target,GamePackets.chat("admin_received: "+plan.moved()));
            giveTiming.record("editor",request.queuedAt(),started,applied,System.nanoTime(),true);};
        java.util.function.Consumer<String> failure=error->{long applied=System.nanoTime();s.nativeGrantPending=false;denyNativeGrant(s,error);giveTiming.record("editor",request.queuedAt(),started,applied,System.nanoTime(),false);};
        if(request.give()!=null){inventories.grantConfig(character(target),request.give().config(),request.give().destination(),itemWorld,target.pos,success,failure);return;}
        ItemStack current=inventory(target).at(request.weapon());
        if(current==null||current.id()!=request.expected().id()){failure.accept("admin_ammo_weapon_changed");return;}
        try{inventories.giveAmmunition(character(target),current,current.id(),null,success,failure);}
        catch(IllegalArgumentException error){failure.accept(error.getMessage());}
    }
    private boolean physicalActive(Session s){return s.physicalCycle!=null&&s.physicalCycle.identity().equals(s.firearm);}
    private void selectHand(Session s,szserver.client.HandPackets.Selection selection){
        if(!s.weaponActions.hand(selection,s.life,System.nanoTime()))enqueue(s,0,GamePackets.chat("weapon_operation_queue_full"));
        advanceWeaponActions(s);
    }
    private void selectHandOverride(Session s,Inventory.Address address){
        if(!s.weaponActions.handOverride(address,s.life,System.nanoTime()))return;
        advanceWeaponActions(s);
    }
    private void selectAddressedHand(Session s,Inventory.Address address){
        // Native equipment selection and temporary held items share the address codec.
        // The aggregate and slot identify the operation, even with both nullable markers.
        var selection=HandPackets.equippedSelection(address);
        var item=selection==null?null:inventory(s).at(address); // a detector may be worn in the slot of the second weapon
        if(selection!=null&&(item==null||!LootTables.metalDetector(item.id())))selectHand(s,selection);
        else selectHandOverride(s,address);
    }
    private void applyHandOverride(Session s,Inventory.Address address){
        if(address==null){
            if(s.handOverride!=null||s.scannerOut){s.handOverride=null;s.scannerOut=false;syncLoadoutHand(s);}
            return;
        }
        if(s.handOverride!=null&&address.equals(s.handOverride.address())){s.handOverride=null;syncLoadoutHand(s);return;} // the same key puts it away
        long life=s.life;var before=s.scanner;if(!s.rust)s.scanner=null; // the Java client asks for the window at once: it has to wait for the new scanner
        inventories.handOverride(character(s),address,override->{if(s.scanner==null)s.scanner=before;
            if(sessions.get(s.address)!=s||s.life!=life||s.hp<=0||s.respawning||s.teleport!=null)return;
            if(override!=null&&inventories.isScanner(override.item().id())){ // a window in the Java client, held in the hands in the Rust client
                if(s.rust)cancelReload(s);s.scanner=override;s.scannerOut=!s.rust;s.handOverride=s.rust?override:null;if(s.rust)s.lastTool=override;s.rustPeer.scanner=override.identity();syncLoadoutHand(s);if(signals!=null)signals.selected(s,s.rust);return;
            }
            if(override!=null){cancelReload(s);s.lastTool=override;}
            s.handOverride=override;s.scannerOut=false;
            syncLoadoutHand(s);
        },error->{if(s.scanner==null)s.scanner=before;if(sessions.get(s.address)==s)syncHand(s);});
    }
    private void queueUnjam(Session s){if(!s.weaponActions.unjam(s.life,System.nanoTime()))enqueue(s,0,GamePackets.chat("weapon_operation_queue_full"));advanceWeaponActions(s);}
    private void startUnjam(Session s){
        if(s.weapon==null||!s.weapon.jamming().jammed()||s.hp<=0||s.holstered||s.respawning||s.teleport!=null||s.physicalPending||physicalActive(s)||inventories.busy(character(s))||s.unjamming!=null||s.unjammingPending||s.reloadAt!=0||s.launcherReload!=null){unjammingDenied++;return;}
        double duration=s.weapon.jamming().duration();if(!Double.isFinite(duration)||duration<=0||duration>120){unjammingDenied++;return;}
        s.unjamming=new Unjamming(System.nanoTime()+(long)(duration*1e9),s.life,s.handContainer,s.firearm,inventory(s).at(new Inventory.Address(0,s.handContainer,0)));unjammingStarted++;
    }
    private void cancelUnjam(Session s){if(s.unjamming!=null){s.unjamming=null;unjammingCanceled++;}}
    private void advanceUnjam(Session s,long now){
        Unjamming operation=s.unjamming;if(operation==null||s.unjammingPending)return;
        ItemStack current=inventory(s).at(new Inventory.Address(0,operation.hand(),0));
        if(s.hp<=0||s.respawning||s.teleport!=null||s.holstered||s.life!=operation.life()||s.handContainer!=operation.hand()||!Objects.equals(s.firearm,operation.identity())||current==null||!current.mergeable(operation.expected())||current.count()!=operation.expected().count()){cancelUnjam(s);return;}
        if(now<operation.deadline()||inventories.busy(character(s)))return;
        s.unjammingPending=true;s.unjamming=null;
        inventories.unjam(character(s),operation.hand(),operation.expected(),plan->{unjammingCompleted++;inventoryChanged(s,plan,()->{s.unjammingPending=false;});},error->{s.unjammingPending=false;unjammingDenied++;if(sessions.get(s.address)==s){syncAmmo(s);enqueue(s,0,GamePackets.chat(error));}});
    }
    /** The Rust client picks its weapon itself and names it in every reload; the server follows. */
    private void followHand(Session s,UUID gun){
        if(!s.rust||gun==null)return;
        takeHand(s,HandRule.follow(gun,s.handContainer,s.holstered,container->inventories.identity(character(s),container)));
    }
    private void takeHand(Session s,int hand){if(hand>=0&&s.hp>0&&!s.respawning){handsFollowed++;selectHand(s,new HandPackets.Selection(hand,false));}}
    private long handsFollowed;
    private void queueReload(Session s,int ammo){
        if(!s.weaponActions.reload(ammo,s.life,System.nanoTime()))enqueue(s,0,GamePackets.chat("weapon_operation_queue_full"));
        advanceWeaponActions(s);
    }
    private void physicalRequest(Session s,byte[] body)throws IOException {
        var request=PhysicalReload.Request.read(body);
        if(!s.weaponActions.physical(request,s.life,System.nanoTime())){physicalDenied++;enqueue(s,0,GamePackets.chat("vr_operation_queue_full"));return;}
        advanceWeaponActions(s);
    }
    private void cancelReload(Session s){
        cancelUnjam(s);cancelLauncherReload(s);
        if(s.reloadAt!=0)enqueue(s,0,Wire.dynamic("365014982",new byte[0]));s.reloadAt=0;s.swing=null;s.animation.cancel();
        for(Session viewer:sessions.values())if(viewer.ready)enqueue(viewer,0,GamePackets.attributes(tick,viewer==s?0:s.entity,Map.of(201,new byte[]{0})));
    }
    private void advanceWeaponActions(Session s){
        if(s.physicalPending||s.unjammingPending||s.weaponActions.isEmpty()||inventories.busy(character(s)))return;
        long now=System.nanoTime();var next=s.weaponActions.peek(s.life,now);if(next==null)return;
        // The client's reload animation may have ended before this owner tick.
        // Finish its accepted magazine write before consuming the first firing request.
        if(next.kind()==WeaponActions.Kind.SHOT&&s.hp>0&&!s.respawning&&s.teleport==null&&s.reloadAt!=0&&now>=s.reloadAt){finishReload(s);return;}
        var action=s.weaponActions.poll(s.life,now);if(action==null)return;
        if(s.hp<=0||s.respawning||s.teleport!=null){if(action.kind()==WeaponActions.Kind.PHYSICAL)physicalDenied++;return;}
        if(action.kind()==WeaponActions.Kind.HAND_OVERRIDE){applyHandOverride(s,action.override());return;}
        if(action.kind()==WeaponActions.Kind.HAND){
            var selection=action.hand();
            boolean holster=selection.holstered()||selection.togglesHolster()&&!s.holstered;
            int container=selection.togglesHolster()||selection.holstered()?s.handContainer:selection.container();
            var held=s.grenadeUse.held();
            if(held!=null&&held.mode()==0&&(holster||container!=held.hand())){
                s.grenadeUse.cancel();
                grenadeUseCanceled++;
            }
            s.visualHand=-1;
            boolean hadOverride=s.handOverride!=null||s.scannerOut;
            s.handOverride=null;s.scannerOut=false;
            if(holster){
                cancelReload(s);
                s.holstered=true;
                syncLoadoutHand(s);
                return;
            }
            if(container==s.handContainer&&!s.holstered){
                if(hadOverride)syncLoadoutHand(s);else syncHand(s);
                return;
            }
            cancelReload(s);
            s.handContainer=container;
            s.holstered=false;
            refreshWeapon(s,()->{
                s.drawUntil=System.nanoTime()+(s.weapon==null?0:(long)(drawSeconds(s.weapon.factory())*1e9));
                syncLoadoutHand(s);
            });
            return;
        }
        if(action.kind()==WeaponActions.Kind.RELOAD){reload(s,action.ammo());return;}if(action.kind()==WeaponActions.Kind.LAUNCHER_RELOAD){reloadLauncher(s,action.ammo());return;}
        if(action.kind()==WeaponActions.Kind.UNJAM){startUnjam(s);return;}
        if(action.kind()==WeaponActions.Kind.SHOT){performShot(s,action.shot());return;}
        cancelUnjam(s);
        var request=action.physical();
        if(s.holstered||s.weapon==null||inventories.physicalMechanism(s.weapon.factory())==null){physicalDenied++;enqueue(s,0,GamePackets.chat("vr_supported_weapon_not_equipped"));return;}
        if(request.equals(s.physicalLast)&&Objects.equals(s.physicalIdentity,s.firearm)&&s.physicalReply!=null){physicalDuplicates++;enqueue(s,0,s.physicalReply);return;}
        s.physicalPending=true;s.reloadAt=0;s.animation.cancel();long life=s.life;UUID firearm=s.firearm;int container=s.handContainer;
        inventories.physicalReload(character(s),container,firearm,request,s.physicalCycle,result->{
            if(sessions.get(s.address)!=s)return;
            Runnable finish=()->{s.physicalPending=false;if(s.hp<=0||s.life!=life||s.handContainer!=container||!Objects.equals(s.firearm,firearm))return;
                var rule=result.result();s.physicalCycle=rule.disabled()?null:rule.cycle();s.physicalLast=request;s.physicalIdentity=firearm;s.physicalReply=rule.reply(request);if(rule.accepted())physicalAccepted++;else physicalDenied++;enqueue(s,0,s.physicalReply);};
            inventoryChanged(s,result.plan(),finish);
        },error->{s.physicalPending=false;physicalDenied++;if(sessions.get(s.address)==s)enqueue(s,0,GamePackets.chat(error));});
    }
    private double drawSeconds(int factory){var p=inventories.catalog().get(factory).properties();double ticks=p.has("draw_time")?p.get("draw_time").getAsDouble():10;return Double.isFinite(ticks)?Math.max(0,Math.min(2400,ticks))/20:.5;}
    private record ShotTarget(Session player,long life,PlayerClones.Clone<Session> copy,World.View bot,int entity){}
    private record AcceptedShot(ShotPackets.Shot packet,GameInventory.Weapon weapon,Map<String,Float> stats,JsonObject ammo,ShotTarget target,long life,int hand,UUID firearm,PlayerRules.Mode mode){}
    private ShotTarget reportedTarget(Session shooter,ShotPackets.Report report){
        if(report==null||report.entity()<0)return null;
        for(Session p:sessions.values())if(p!=shooter&&p.ready&&p.hp>0&&p.gameplayMode==PlayerRules.Mode.STALKER&&p.entity==report.entity()&&shooter.gameplayMode==PlayerRules.Mode.STALKER)return new ShotTarget(p,p.life,null,null,p.entity);
        if(shooter.gameplayMode==PlayerRules.Mode.STALKER||administrator(shooter))for(var c:clones.all())if(c.health>0&&c.recipients.contains(shooter)&&c.entity==report.entity())return new ShotTarget(null,0,c,null,c.entity);
        if(shooter.gameplayMode==PlayerRules.Mode.STALKER)for(var bot:world.snapshot().entities())if(bot.health()>0&&shooter.bots.contains(botKey(bot))&&Objects.equals(botEntities.get(botKey(bot)),report.entity()))return new ShotTarget(null,0,null,bot,report.entity());
        return null;
    }
    private boolean primaryLauncher(Session s){return s.weapon!=null&&inventories.explosives().containsKey(s.weapon.ammo());}
    private void fireStream(Session s){
        var weapon=s.weapon;
        long now=System.nanoTime();
        if(ceasefire(s)||weapon==null||weapon.stream()==null||weapon.jamming().jammed()||s.hp<=0||s.holstered||s.handOverride!=null
                ||s.respawning||s.teleport!=null||s.physicalPending||s.unjamming!=null||s.unjammingPending
                ||!s.weaponActions.isEmpty()||inventories.busy(character(s))||s.reloadAt!=0||s.launcherReload!=null
                ||now<s.drawUntil||!ShotTiming.allowed(now,s.nextAttack,null,0,weapon.profile().rpm())
                ||vehicles.driving(s)!=null&&!vehicleActions.windowFire(s,now)||drones.owned(s)!=null&&drones.owned(s).piloting())return;
        boolean infinite=administrator(s);
        if(!infinite&&s.rounds<=0){syncAmmoCounter(s);return;}
        int hand=s.handContainer,remaining=infinite?s.rounds:s.rounds-1;
        long life=s.life;
        double[] origin=CharacterScale.eye(s.pos,s.posture.locomotion(),s.characterScale);
        double yaw=Math.toRadians(s.yaw),pitch=Math.toRadians(s.pitch);
        double[] direction={-Math.sin(yaw)*Math.cos(pitch),-Math.sin(pitch),Math.cos(yaw)*Math.cos(pitch)};
        s.lastShot=now;
        s.nextAttack=ShotTiming.next(now,s.nextAttack,null,weapon.profile().rpm());
        Runnable fired=()->{
            if(sessions.get(s.address)!=s||s.life!=life||s.hp<=0||s.holstered||s.handContainer!=hand||s.weapon!=weapon)return;
            s.rounds=remaining;
            syncAmmo(s);
            shots++;
            float interval=(float)(60/weapon.profile().rpm());
            for(Session viewer:sessions.values())if(viewer.ready&&viewer!=s)
                enqueue(viewer,0,Wire.dynamic("1176115659",Wire.bytes(out->{out.writeInt(s.entity);out.writeBoolean(false);out.writeFloat(interval);})));
            streamDamage(s,weapon,life,now,origin,direction);
            var profile=weapon.profile();
            double range=profile.range();
            double[] end={origin[0]+direction[0]*range,origin[1]+direction[1]*range,origin[2]+direction[2]*range};
            var ammunition=inventories.catalog().get(weapon.ammo()).properties();
            var stats=s.stats;
            damageSceneRay(s,origin,end,SceneDamage.Kind.BURN,d->profile.bulletDamage(d,false,stats,Map.of(),ammunition));
        };
        if(infinite){fired.run();return;}
        Inventory.Address address=new Inventory.Address(0,hand,0);
        ItemStack expected=inventory(s).at(address);
        if(expected==null||expected.id()!=weapon.factory())return;
        byte[] state=weapon.magazineState(remaining);
        inventories.mutate(character(s),before->{
            if(before.at(address)!=expected)throw new IllegalArgumentException("stream_weapon_changed");
            return before.replace(Map.of(address,expected.state(state)),1);
        },plan->fired.run(),error->{if(sessions.get(s.address)==s)syncAmmo(s);});
    }

    private record StreamTarget(ShotTarget target,double distance,double[] point){}
    private void streamDamage(Session s,GameInventory.Weapon weapon,long life,long started,double[] origin,double[] direction){
        var rules=weapon.stream();
        double range=weapon.profile().range();
        double spread=Math.tan(Math.toRadians(s.animation.aiming()?rules.aimedSpread():rules.hipSpread()));
        List<StreamTarget> candidates=new ArrayList<>();
        if(s.gameplayMode==PlayerRules.Mode.STALKER){
            for(Session target:sessions.values())if(target!=s&&target.ready&&target.hp>0&&target.gameplayMode==PlayerRules.Mode.STALKER)
                addStreamPlayer(candidates,new ShotTarget(target,target.life,null,null,target.entity),origin,direction,range,spread,
                        target.pos,target.posture.locomotion(),target.characterScale);
            for(var bot:world.snapshot().entities()){
                Integer id=botEntities.get(botKey(bot));
                if(id==null||bot.health()<=0||!s.bots.contains(botKey(bot)))continue;
                StreamTarget closest=null;
                for(var box:bot.collisionParts()){
                    var candidate=streamTarget(new ShotTarget(null,0,null,bot,id),origin,direction,range,spread,
                            new double[]{box.x(),box.y(),box.z()},new double[]{box.xx(),box.yy(),box.zz()});
                    if(candidate!=null&&(closest==null||candidate.distance()<closest.distance()))closest=candidate;
                }
                if(closest!=null)candidates.add(closest);
            }
        }
        for(var clone:clones.all())if(clone.health>0&&clone.recipients.contains(s))
            addStreamPlayer(candidates,new ShotTarget(null,0,clone,null,clone.entity),origin,direction,range,spread,
                    clone.state.position,clone.state.locomotion,clone.state.scale);
        if(candidates.isEmpty()){lastShot=Map.of("stage","miss","authority","server-stream","origin",origin);return;}
        candidates.sort(Comparator.comparingDouble(StreamTarget::distance));
        if(candidates.size()>16)candidates.subList(16,candidates.size()).clear();
        var rays=candidates.stream().map(c->new szserver.world.MapObstructionAccess.Ray(point(origin),point(c.point()))).toList();
        fpvMap.nearestVisible(rays).whenComplete((result,error)->{
            if(!combatCompleted.offer(()->{
                if(sessions.get(s.address)!=s||s.life!=life||s.hp<=0||s.weapon!=weapon||s.holstered
                        ||System.nanoTime()-started>1_000_000_000L)return;
                if(error!=null){visibilityErrors++;return;}
                try{result.authorization().checkCurrent();}catch(IllegalArgumentException stale){visibilityErrors++;return;}
                if(result.index()<0){blockedHits++;return;}
                applyStreamHit(s,weapon,life,started,origin,candidates.get(result.index()));
            }))combatCompletionDrops.incrementAndGet();
        });
    }
    private void addStreamPlayer(List<StreamTarget> candidates,ShotTarget target,double[] origin,double[] direction,
                                 double range,double spread,double[] pos,int posture,float scale){
        double r=CharacterScale.radius(scale),h=CharacterScale.height(posture,scale);
        var candidate=streamTarget(target,origin,direction,range,spread,
                new double[]{pos[0]-r,pos[1],pos[2]-r},new double[]{pos[0]+r,pos[1]+h,pos[2]+r});
        if(candidate!=null)candidates.add(candidate);
    }
    private static StreamTarget streamTarget(ShotTarget target,double[] origin,double[] direction,double range,double spread,double[] lo,double[] hi){
        double projection=0;
        for(int i=0;i<3;i++)projection+=((lo[i]+hi[i])*.5-origin[i])*direction[i];
        if(projection<=0||projection>range+2)return null;
        double margin=Math.max(0,spread)*Math.min(range,projection);
        double[] expandedLo=lo.clone(),expandedHi=hi.clone();
        for(int i=0;i<3;i++){expandedLo[i]-=margin;expandedHi[i]+=margin;}
        double distance=rayBox(origin,direction,expandedLo,expandedHi,range);
        if(distance<0)return null;
        double[] impact=new double[3];
        for(int i=0;i<3;i++)impact[i]=Math.max(lo[i],Math.min(hi[i],origin[i]+direction[i]*distance));
        double squared=0;
        for(int i=0;i<3;i++){double delta=impact[i]-origin[i];squared+=delta*delta;}
        return squared<=range*range?new StreamTarget(target,Math.sqrt(squared),impact):null;
    }
    private void applyStreamHit(Session s,GameInventory.Weapon weapon,long life,long started,double[] origin,StreamTarget contact){
        var target=contact.target();
        var rules=weapon.stream();
        BotKey bot=target.bot()==null?null:botKey(target.bot());
        java.util.function.BooleanSupplier valid=()->sessions.get(s.address)==s&&s.life==life&&s.hp>0&&s.weapon==weapon&&!s.holstered&&s.teleport==null
                &&(target.player()!=null?sessions.get(target.player().address)==target.player()&&target.player().life==target.life()&&target.player().hp>0
                    :target.copy()!=null?clones.live(target.copy())&&target.copy().health>0
                    :world.snapshot().entities().stream().anyMatch(v->bot.equals(botKey(v))&&v.health()>0));
        if(!valid.getAsBoolean())return;
        UUID event=UUID.nameUUIDFromBytes((character(s)+":"+weapon.identity()+":"+started).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        combatBarriers.submit(event,origin,contact.point(),Math.max(.001f,rules.damage(weapon.profile(),contact.distance(),1,false,s.stats,Map.of())),valid,()->{
            if(target.player()!=null&&!areaRelations.allowsPlayerDamage(allianceState.friendlyFire(),areaActor(s),areaActor(target.player())))return;
            StreamHit previous=s.streamHit;
            if(previous!=null&&started<=previous.at())return;
            int count=previous!=null&&started-previous.at()<=rules.seriesResetNanos()&&weapon.identity().equals(previous.firearm())
                    &&target.entity()==previous.target()&&target.life()==previous.targetLife()&&target.copy()==previous.copy()
                    &&Objects.equals(bot,previous.bot())?Math.min(rules.seriesLimit(),previous.count()+1):1;
            Map<String,Float> stats=target.player()!=null?target.player().stats:target.copy()!=null?target.copy().state.stats:target.bot().stats();
            float damage=rules.damage(weapon.profile(),contact.distance(),count,bot!=null,s.stats,stats);
            s.streamHit=new StreamHit(weapon.identity(),target.entity(),target.life(),target.copy(),bot,count,started);
            if(target.player()!=null){if(damage(s,DeathSource.FIRE,target.player(),damage,origin,contact.point(),new double[3],false))hits++;}
            else if(target.copy()!=null){hits++;damageClone(s,target.copy(),damage,contact.point(),new double[3],false);}
            else damageBot(s,target.bot(),damage,false,contact.point(),new double[3]);
            lastShot=Map.of("stage","hit","authority","server-stream","target",target.entity(),"distance",contact.distance(),"series",count);
        },shield->lastShot=Map.of("stage","shield","authority","server-stream","target",target.entity()));
    }
    private void queueLauncherReload(Session s,int ammo){
        if(!s.weaponActions.launcherReload(ammo,s.life,System.nanoTime()))enqueue(s,0,GamePackets.chat("weapon_operation_queue_full"));
        advanceWeaponActions(s);
    }
    private void cancelLauncherReload(Session s){
        if(s.launcherReload==null)return;s.launcherReload=null;underbarrelReloadCanceled++;s.animation.cancel();enqueue(s,0,UnderbarrelPackets.finished());
    }
    private void reloadLauncher(Session s,int requested){
        if(quietZone(s))return;
        if(s.weapon==null||s.weapon.launcher()==null||s.hp<=0||s.holstered||s.respawning||s.teleport!=null||s.physicalPending||physicalActive(s)||s.launcherReload!=null||s.unjamming!=null||s.unjammingPending||s.reloadAt!=0||inventories.busy(character(s)))return;
        var launcher=s.weapon.launcher();if(launcher.rounds()!=0)return;
        int selected=requested;
        if(selected==0){
            boolean remembered=launcher.ammunition().contains(launcher.remembered())&&(administrator(s)||inventory(s).items().entrySet().stream().anyMatch(e->e.getKey().aggregate()==1&&e.getValue().id()==launcher.remembered()));
            selected=remembered?launcher.remembered():administrator(s)?launcher.ammunition().get(0):inventory(s).items().entrySet().stream().filter(e->e.getKey().aggregate()==1&&launcher.ammunition().contains(e.getValue().id())).mapToInt(e->e.getValue().id()).findFirst().orElse(0);
        }
        final int ammo=selected;if(!launcher.ammunition().contains(ammo)||!administrator(s)&&inventory(s).items().entrySet().stream().noneMatch(e->e.getKey().aggregate()==1&&e.getValue().id()==ammo))return;
        ItemStack expected=inventory(s).at(new Inventory.Address(0,s.handContainer,0));
        s.launcherReload=new LauncherReload(System.nanoTime()+(long)(launcher.reload()*1e9),s.life,s.handContainer,s.firearm,launcher.identity(),ammo,expected);s.animation.reload((float)launcher.reload());
        for(Session viewer:sessions.values())if(viewer.ready)enqueue(viewer,0,UnderbarrelPackets.reload(viewer==s?0:s.entity,launcher.reload(),ammo));
    }
    private void advanceLauncherReload(Session s,long now){
        LauncherReload pending=s.launcherReload;if(pending==null)return;
        if(s.hp<=0||s.holstered||s.respawning||s.teleport!=null||s.life!=pending.life()||s.handContainer!=pending.hand()||!Objects.equals(s.firearm,pending.firearm())||inventory(s).at(new Inventory.Address(0,pending.hand(),0))!=pending.expected()){cancelLauncherReload(s);return;}
        if(now<pending.deadline()||inventories.busy(character(s))||grenadeBridge.busy(character(s)))return;
        s.launcherReload=null;
        inventories.reloadLauncher(character(s),pending.hand(),pending.expected(),pending.launcher(),pending.ammo(),administrator(s),plan->{underbarrelReloads++;if(sessions.get(s.address)==s){enqueue(s,0,UnderbarrelPackets.finished());inventoryChanged(s,plan,()->{});}},error->{underbarrelDenied++;if(sessions.get(s.address)==s){enqueue(s,0,UnderbarrelPackets.finished());syncAmmo(s);enqueue(s,0,GamePackets.chat(error));}});
    }
    private void unloadWeapon(Session s,InventoryPackets.WeaponUnload request){
        int owner=request.owner();
        var address=request.address();
        Runnable ack=()->enqueue(s,0,InventoryPackets.ack(owner,request.sequence()));
        java.util.function.Consumer<String> reject=error->{inventorySnapshot(s,owner);ack.run();enqueue(s,0,GamePackets.chat(error));};
        if(!s.inventoryScreen.visible(owner,address)){reject.accept("inventory_owner");return;}
        if(!InventoryScreen.available(s.hp,s.respawning)||s.teleport!=null||s.reloadAt!=0
                ||s.launcherReload!=null||s.unjamming!=null||s.unjammingPending||s.physicalPending||physicalActive(s)
                ||!s.weaponActions.isEmpty()||grenadeBridge.busy(character(s))||s.grenadeUse.held()!=null){
            reject.accept("Сейчас разрядить оружие нельзя.");
            return;
        }
        inventories.unloadWeapon(character(s),address,plan->inventoryChanged(s,plan,ack),reject);
    }
    private void unloadLauncher(Session s,UnderbarrelPackets.Unload request){
        int owner=request.owner();var address=request.address();Runnable ack=()->enqueue(s,0,InventoryPackets.ack(owner,request.sequence()));
        java.util.function.Consumer<String> reject=error->{inventorySnapshot(s,owner);ack.run();enqueue(s,0,GamePackets.chat(error));};
        if(s.hp<=0||s.respawning||s.teleport!=null||s.reloadAt!=0||s.launcherReload!=null||s.unjamming!=null||s.unjammingPending||physicalActive(s)||grenadeBridge.busy(character(s))||s.grenadeUse.held()!=null){reject.accept("launcher_unload_busy");return;}
        if(!s.inventoryScreen.visible(owner,address)){reject.accept("inventory_owner");return;}
        inventories.unloadLauncher(character(s),address,plan->inventoryChanged(s,plan,ack),reject);
    }
    private void launchUnderbarrel(Session s){
        if(quietZone(s))return;
        long now=System.nanoTime();
        if(s.weapon==null||s.weapon.launcher()==null||s.hp<=0||s.holstered||s.respawning||s.teleport!=null||s.physicalPending||s.unjamming!=null||s.unjammingPending||!s.weaponActions.isEmpty()||inventories.busy(character(s))||grenadeBridge.busy(character(s))||s.reloadAt!=0||s.launcherReload!=null||now<s.drawUntil||now<s.nextAttack||drones.owned(s)!=null&&drones.owned(s).piloting())return;
        var launcher=s.weapon.launcher();if(launcher.rounds()!=1)return;int ammo=launcher.ammo();var profile=grenadeProfiles.get(ammo);
        if(profile==null){underbarrelDenied++;syncAmmo(s);enqueue(s,0,GamePackets.chat("launcher_ammunition_unavailable:"+ammo));return;}
        Inventory.Address address=new Inventory.Address(0,s.handContainer,0);ItemStack expected=inventory(s).at(address);if(expected==null||expected.id()!=s.weapon.factory()||s.weapon.launcherMagazines()==null)return;
        var origin=GrenadePackets.origin(CharacterScale.eye(s.pos,s.posture.locomotion(),s.characterScale),s.yaw,s.pitch);var launchVelocity=LauncherPackets.velocity(profile,s.yaw,s.pitch);var operation=new ThrownGrenade(s,character(s),s.grant.name(),areaActor(s),-1,profile);long life=s.life;
        s.nextAttack=now+(long)(launcher.cooldown()*1e9);s.lastShot=now;
        grenadeBridge.launchMagazine(character(s),s.grant.name(),address,expected,s.weapon.launcherMagazines().state(s.rounds),ammo,profile.flight(),origin,launchVelocity,operation.context,id->{
            publishGrenadeLaunch(id,operation,ammo,origin,launchVelocity);underbarrelShots++;grenadeThrows++;shots++;
            if(sessions.get(s.address)==s){refreshWeapon(s,()->syncAmmo(s));if(s.life==life)for(Session viewer:sessions.values())if(viewer.ready&&viewer!=s)enqueue(viewer,0,LauncherPackets.fired(s.entity,60/Math.max(.001,launcher.cooldown())));}
        },error->{underbarrelDenied++;if(sessions.get(s.address)==s){refreshWeapon(s,()->syncAmmo(s));enqueue(s,0,GamePackets.chat(error));}});
    }
    private void launchPrimary(Session s){
        if(quietZone(s))return;
        if(s.weapon!=null&&s.weapon.jamming().jammed()){primaryLauncherDenied++;return;}
        long now=System.nanoTime();
        if(!primaryLauncher(s)||s.hp<=0||s.holstered||s.respawning||s.teleport!=null||s.physicalPending||s.unjamming!=null||s.unjammingPending||!s.weaponActions.isEmpty()||inventories.busy(character(s))||grenadeBridge.busy(character(s))||s.rounds<=0||s.reloadAt!=0||s.launcherReload!=null||now<s.drawUntil||now<s.nextAttack||drones.owned(s)!=null&&drones.owned(s).piloting())return;
        int ammo=s.weapon.ammo();var profile=grenadeProfiles.get(ammo);
        if(profile==null){primaryLauncherDenied++;syncAmmo(s);enqueue(s,0,GamePackets.chat("launcher_ammunition_unavailable:"+ammo));return;}
        Inventory.Address address=new Inventory.Address(0,s.handContainer,0);ItemStack expected=inventory(s).at(address);
        if(expected==null||expected.id()!=s.weapon.factory())return;
        int remaining=s.rounds-1;long life=s.life;UUID firearm=s.firearm;double rpm=s.weapon.profile().rpm();
        var origin=GrenadePackets.origin(CharacterScale.eye(s.pos,s.posture.locomotion(),s.characterScale),s.yaw,s.pitch);var launchVelocity=LauncherPackets.velocity(profile,s.yaw,s.pitch);
        var operation=new ThrownGrenade(s,character(s),s.grant.name(),areaActor(s),-1,profile);
        s.nextAttack=now+(long)(60/rpm*1e9);s.lastShot=now;
        grenadeBridge.launchMagazine(character(s),s.grant.name(),address,expected,s.weapon.magazines().state(remaining),ammo,profile.flight(),origin,launchVelocity,operation.context,id->{
            publishGrenadeLaunch(id,operation,ammo,origin,launchVelocity);primaryLauncherShots++;grenadeThrows++;shots++;
            if(sessions.get(s.address)==s){if(s.life==life&&s.handContainer==address.container()&&Objects.equals(s.firearm,firearm)){s.rounds=remaining;syncAmmo(s);}else refreshWeapon(s,()->syncAmmo(s));}
            if(sessions.get(s.address)==s&&s.life==life)for(Session viewer:sessions.values())if(viewer.ready&&viewer!=s)enqueue(viewer,0,LauncherPackets.fired(s.entity,rpm));
        },error->{primaryLauncherDenied++;if(sessions.get(s.address)==s){refreshWeapon(s,()->syncAmmo(s));enqueue(s,0,GamePackets.chat(error));}});
    }
    private void shot(Session shooter,byte[] raw)throws Exception{
        if(quietZone(shooter))return;
        if(primaryLauncher(shooter)||shooter.weapon!=null&&shooter.weapon.stream()!=null
                ||vehicles.driving(shooter)!=null&&!vehicleActions.windowFire(shooter,System.nanoTime()))return;
        var packet=ShotPackets.read(raw);
        if(shooter.rust&&shooter.handOverride==null)takeHand(shooter,HandRule.shooting(shooter.handContainer,shooter.holstered,container->inventory(shooter).at(new Inventory.Address(0,container,0))!=null));
        if(!shooter.weaponActions.shot(packet,raw.length,shooter.life,System.nanoTime())){enqueue(shooter,0,GamePackets.chat("weapon_operation_queue_full"));return;}
        endProtection(shooter);advanceWeaponActions(shooter);
    }
    /** The Rust client sends no hit report, so the server takes the first living target on the ray: players and
     * replicated bots by their collision boxes, widened for moving targets. Terrain is checked before damage. */
    private ShotPackets.Shot serverHit(Session shooter,ShotPackets.Shot shot){
        if(shooter.weapon==null)return shot;
        double[] origin=shot.origin().vector(),dir=shot.direction();double best=shooter.weapon.profile().range();int entity=-1,zone=0;
        RayTarget found=rayTarget(shooter,origin,dir,best,shot.seen());if(found!=null){best=found.distance();entity=found.entity();zone=found.zone();}
        if(entity<0){ // report "nothing hit" at the end of the ray, so finishShot can damage scene objects
            serverHitMisses++;double[] end=shot.tracer(best);
            return new ShotPackets.Shot(shot.origin(),shot.end(),shot.flags(),shot.seed(),shot.sequence(),shot.serverTick(),new ShotPackets.Report(-1,0,new ShotPackets.Point(end[0],end[1],end[2])),shot.nativeBody());
        }
        serverHits++;
        var impact=new ShotPackets.Point(origin[0]+dir[0]*best,origin[1]+dir[1]*best,origin[2]+dir[2]*best);
        return new ShotPackets.Shot(shot.origin(),shot.end(),shot.flags(),shot.seed(),shot.sequence(),shot.serverTick(),new ShotPackets.Report(entity,zone,impact),shot.nativeBody());
    }
    /** The Java client reports whom it hit. Which part of a person that was follows the same rule as for the other client. */
    private ShotPackets.Shot sameZone(ShotPackets.Shot shot){
        var report=shot.report();if(report==null||report.entity()<0)return shot;double[] origin=shot.origin().vector(),dir=shot.direction(),seen=shot.seen().get(report.entity());PlayerBody.Hit hit=null;
        for(Session p:sessions.values())if(p.entity==report.entity())hit=PlayerBody.hit(origin,dir,seenAt(seen,p.pos[0],p.pos[1],p.pos[2]),p.yaw,p.posture.locomotion(),p.characterScale,.05,2000);
        if(hit==null)for(World.View bot:world.snapshot().entities()){
            Integer id=botEntities.get(botKey(bot));if(id==null||id!=report.entity()||MobVisuals.species(bot.id())!=null)continue;
            hit=PlayerBody.hit(origin,dir,seenAt(seen,bot.x(),bot.y(),bot.z()),personHeading(bot,botHeadings.getOrDefault(botKey(bot),bot.yaw())),bot.posture(),1,.05,2000);
        }
        if(hit==null||hit.zone()==report.group())return shot;
        return new ShotPackets.Shot(shot.origin(),shot.end(),shot.flags(),shot.seed(),shot.sequence(),shot.serverTick(),new ShotPackets.Report(report.entity(),hit.zone(),report.impact()),shot.nativeBody());
    }
    private long serverHits,serverHitMisses;
    private record RayTarget(int entity,double distance,int zone){boolean head(){return zone==PlayerBody.HEAD;}}
    /** Rough box of a mutant for knives and fists. */
    private static szserver.world.SceneCollision.Box mobBox(MobVisuals.Species mob,World.View bot,double grow){
        double r=switch(mob.key()){case "dog"->.65;case "boar"->.8;case "flesh"->.85;case "snork"->.55;case "krovosos"->.5;case "tushkan"->.4;default->.6;}+grow;
        double h=switch(mob.key()){case "dog"->1.0;case "boar"->1.25;case "flesh"->1.55;case "snork"->1.1;case "krovosos"->2.0;case "tushkan"->.7;default->1.2;};
        return new szserver.world.SceneCollision.Box(bot.x()-r,bot.y()-.1,bot.z()-r,bot.x()+r,bot.y()+h,bot.z()+r);
    }
    private List<Object> nearestCreatures(){
        var out=new ArrayList<Object>();var ears=readySessions();if(ears.isEmpty())return out;var bots=new ArrayList<>(world.snapshot().entities());bots.removeIf(b->b.health()<=0||!botEntities.containsKey(botKey(b)));
        java.util.function.ToDoubleFunction<World.View> far=b->ears.stream().mapToDouble(s->Math.hypot(s.pos[0]-b.x(),s.pos[2]-b.z())).min().orElse(1e9);bots.sort(Comparator.comparingDouble(far));
        for(var b:bots.subList(0,Math.min(8,bots.size()))){var mob=MobVisuals.species(b.id());out.add(Map.of("entity",botEntities.get(botKey(b)),"kind",mob==null?b.kind():mob.key(),"position",List.of(b.x(),b.y(),b.z()),"yaw",botHeadings.getOrDefault(botKey(b),b.yaw()),"posture",b.posture(),"health",b.health()));}
        return out;
    }
    /** The place where the shooter saw a target, unless it is too far from the real one. */
    private double[] seenAt(double[] seen,double x,double y,double z){
        if(seen==null)return new double[]{x,y,z};lastSeen=List.of(seen[0]-x,seen[1]-y,seen[2]-z);
        return Math.hypot(seen[0]-x,seen[2]-z)>3||Math.abs(seen[1]-y)>3?new double[]{x,y,z}:new double[]{seen[0],y,seen[2]};
    }
    private volatile Object lastSeen=List.of();
    /** First living target on a ray. */
    private RayTarget rayTarget(Session shooter,double[] origin,double[] dir,double range,Map<Integer,double[]> seen){
        if(shooter.gameplayMode!=PlayerRules.Mode.STALKER)return null;
        PlayerBody.Hit best=null;int entity=-1;
        for(Session p:sessions.values()){
            if(p==shooter||!p.ready||p.hp<=0||p.gameplayMode!=PlayerRules.Mode.STALKER)continue;
            var hit=PlayerBody.hit(origin,dir,seenAt(seen.get(p.entity),p.pos[0],p.pos[1],p.pos[2]),p.yaw,p.posture.locomotion(),p.characterScale,.05,best==null?range:best.distance());
            if(hit!=null){best=hit;entity=p.entity;}
        }
        for(World.View bot:world.snapshot().entities()){
            Integer id=botEntities.get(botKey(bot));if(id==null||bot.health()<=0||!shooter.bots.contains(botKey(bot)))continue;
            double[] known=seen.get(id),at=seenAt(known,bot.x(),bot.y(),bot.z());double grow=known!=null?.05:Math.min(.6,.12+.1*Math.hypot(bot.vx(),bot.vz())),far=best==null?range:best.distance();
            float yaw=botHeadings.getOrDefault(botKey(bot),bot.yaw());var mob=MobVisuals.species(bot.id());
            var hit=mob!=null?MobBody.hit(mob.key(),origin,dir,at,yaw,grow,far):PlayerBody.hit(origin,dir,at,personHeading(bot,yaw),bot.posture(),1,grow,far);
            if(hit!=null){best=hit;entity=id;}
        }
        return best==null?null:new RayTarget(entity,best.distance(),best.zone());
    }
    /** Some rifles hit harder the less health the target has left. */
    private double woundedFactor(szserver.inventory.WeaponProfile gun,ShotTarget target){
        if(target.player()!=null)return gun.execute(target.player().hp,target.player().maxHp);if(target.bot()==null)return 1;
        for(var v:world.snapshot().entities())if(botKey(v).equals(botKey(target.bot())))return gun.execute(v.health(),v.maximumHealth());return 1;
    }
    private long pelletShots,pelletHits;
    /** Each pellet is traced separately; damage per target is summed and applied once. */
    private boolean firePellets(Session shooter,AcceptedShot accepted,int count,double[] origin,double[] dir){
        var profile=accepted.weapon().profile();JsonObject weapon=inventories.catalog().get(accepted.weapon().factory()).properties();
        record Volley(ShotTarget target,double[] impact,float[] sum,boolean[] head){}
        var volleys=new LinkedHashMap<Integer,Volley>();var seen=accepted.packet().seen();var claimed=accepted.target();var claim=accepted.packet().report();pelletShots++;
        var rays=Pellets.directions(dir,Pellets.halfAngle(weapon,accepted.ammo(),shooter.animation.aiming()),count,accepted.packet().seed());
        for(int n=0;n<rays.length;n++){
            double[] d=rays[n];RayTarget hit=rayTarget(shooter,origin,d,profile.range(),seen);
            // The middle pellet keeps the target reported by the client.
            if(n==0&&claimed!=null&&claim!=null&&claim.entity()==claimed.entity()){double far=accepted.packet().origin().distance(claim.impact());if(far<=profile.range()+2)hit=new RayTarget(claimed.entity(),far,claim.group());}
            if(hit==null)continue;
            final RayTarget at=hit;ShotTarget target=claimed!=null&&claimed.entity()==at.entity()?claimed:reportedTarget(shooter,new ShotPackets.Report(at.entity(),at.zone(),new ShotPackets.Point(origin[0],origin[1],origin[2])));
            if(target==null)continue;
            var volley=volleys.computeIfAbsent(at.entity(),k->new Volley(target,new double[]{origin[0]+d[0]*at.distance(),origin[1]+d[1]*at.distance(),origin[2]+d[2]*at.distance()},new float[3],new boolean[1]));
            Map<String,Float> stats=target.player()!=null?target.player().stats:target.copy()!=null?target.copy().state.stats:target.bot().stats();
            boolean limb=at.zone()==PlayerBody.LIMB;float pellet=(float)(profile.bulletDamage(at.distance(),at.head(),accepted.stats(),stats,accepted.ammo())*(limb?profile.limbMultiplier():1));volley.sum()[0]+=pellet;
            if(!at.head()&&!limb){volley.sum()[1]+=pellet;volley.sum()[2]+=(float)profile.bulletDamage(at.distance(),false,accepted.stats(),Map.of(),accepted.ammo());}
            volley.head()[0]|=at.head();pelletHits++;
        }
        double[] impulse=GamePackets.bulletImpulse(dir,profile.damageAt(0));
        for(var v:volleys.values()){
            var target=v.target();float amount=v.sum()[0]*(float)(woundedFactor(profile,target)*(target.bot()!=null&&"mutant".equals(killKind(target.bot().id()))?MutantDamage.bullet(weapon,accepted.ammo()):1));
            if(!(amount>0))continue;
            PlateShot plate=target.player()==null||!(v.sum()[1]>0)?null:plateShot(v.sum()[2]*woundedFactor(profile,target),v.sum()[1]/v.sum()[0],profile,accepted.weapon().factory(),accepted.ammo());
            Runnable apply=()->{
                if(target.player()!=null){if(sessions.get(target.player().address)==target.player()&&target.player().life==target.life()&&target.player().hp>0&&playerHit(shooter,target.player(),accepted,count,v.head()[0]?2:1,distance(origin,v.impact()),amount,target.player().hp)&&damage(shooter,DeathSource.BULLET.lethal(lethalShot(accepted.weapon())),target.player(),amount,origin,v.impact(),impulse,v.head()[0],plate)){hits++;stopped(target.player(),amount,weapon,accepted.ammo());}}
                else if(target.copy()!=null){if(clones.live(target.copy())){hits++;damageClone(shooter,target.copy(),amount,v.impact(),impulse,v.head()[0]);}}
                else damageBot(shooter,target.bot(),amount,v.head()[0],v.impact(),impulse);
            };
            if(!shooter.rust&&target==claimed)apply.run();else visibleDamage(origin,v.impact(),()->sessions.get(shooter.address)==shooter&&shooter.life==accepted.life(),apply,0);
        }
        return !volleys.isEmpty();
    }
    private void performShot(Session shooter,ShotPackets.Shot received){
        final ShotPackets.Shot packet=shooter.rust&&received.report()==null?serverHit(shooter,received):sameZone(received);
        if(primaryLauncher(shooter)||shooter.weapon!=null&&shooter.weapon.stream()!=null
                ||vehicles.driving(shooter)!=null&&!vehicleActions.windowFire(shooter,System.nanoTime()))return;
        var shotKey=new ShotKey(packet.seed(),packet.sequence());long now=System.nanoTime();
        shooter.seenShots.values().removeIf(t->now-t>=30_000_000_000L);
        if(shooter.seenShots.containsKey(shotKey)||shooter.hp<=0||shooter.holstered||shooter.handOverride!=null||shooter.weapon==null||shooter.weapon.jamming().jammed()||shooter.unjamming!=null||shooter.unjammingPending||shooter.physicalPending||physicalActive(shooter)&&!shooter.physicalCycle.canFire()||inventories.busy(character(shooter))||(!administrator(shooter)&&shooter.rounds==0)||shooter.reloadAt!=0||shooter.launcherReload!=null||now<shooter.drawUntil||!ShotTiming.allowed(now,shooter.nextAttack,shooter.lastShotClientTick,packet.serverTick(),shooter.weapon.profile().rpm()))return;
        if(shooter.seenShots.size()>=4096)shooter.seenShots.remove(shooter.seenShots.keySet().iterator().next());shooter.seenShots.put(shotKey,now);
        var accepted=new AcceptedShot(packet,shooter.weapon,shooter.stats,inventories.catalog().get(shooter.weapon.ammo()).properties().deepCopy(),reportedTarget(shooter,packet.report()),shooter.life,shooter.handContainer,shooter.firearm,shooter.gameplayMode);
        shooter.sequence=packet.sequence();shooter.lastShot=now;shooter.nextAttack=ShotTiming.next(now,shooter.nextAttack,shooter.lastShotClientTick,shooter.weapon.profile().rpm());shooter.lastShotClientTick=packet.serverTick();
        if(administrator(shooter)){shots++;syncAmmo(shooter);finishShot(shooter,accepted);return;}
        PhysicalReload.Cycle cycle=physicalActive(shooter)?shooter.physicalCycle.shot(inventories.physicalMechanism(shooter.weapon.factory())):null;
        JsonObject progress=PhysicalReload.progress(inventories.gameplay(character(shooter)),accepted.firearm(),cycle);int rounds=shooter.rounds-1;byte[] magazine=shooter.weapon.magazines().state(rounds);Inventory.Address address=new Inventory.Address(0,accepted.hand(),0);ItemStack expected=inventory(shooter).at(address);
        inventories.mutate(character(shooter),before->{if(!Objects.equals(before.at(address),expected))throw new IllegalArgumentException("shot_weapon_changed");return before.replace(Map.of(address,expected.state(magazine)),1);},progress,plan->{
            shots++;if(sessions.get(shooter.address)!=shooter)return;
            if(shooter.life!=accepted.life()||shooter.handContainer!=accepted.hand()||!Objects.equals(shooter.firearm,accepted.firearm())){refreshWeapon(shooter,()->syncAmmo(shooter));return;}
            addWear(shooter,address,care.weaponPoints);shooter.rounds=rounds;shooter.physicalCycle=cycle;syncAmmo(shooter);if(shooter.hp>0&&!shooter.holstered&&shooter.gameplayMode==accepted.mode())finishShot(shooter,accepted);
        },error->{if(sessions.get(shooter.address)==shooter){syncAmmo(shooter);enqueue(shooter,0,GamePackets.chat(error));}});
    }
    private Map<String,Object> lastPlayerHit=Map.of();
    /** For /health: what the last hit on a player was made of. */
    private boolean playerHit(Session shooter,Session victim,AcceptedShot shot,int pellets,int zone,double range,float amount,float before){
        var hit=new LinkedHashMap<String,Object>();hit.put("from",shooter.grant.name());hit.put("to",victim.grant.name());hit.put("rust",shooter.rust);hit.put("weapon",shot.weapon().factory());hit.put("ammo",shot.weapon().ammo());hit.put("pellets",pellets);
        hit.put("zone",zone);hit.put("range",range);hit.put("gun",shot.weapon().profile().damageAt(range));hit.put("resistance",victim.stats.getOrDefault("bullet_dmg_factor",0f));hit.put("beforePlate",amount);hit.put("health",List.of(before,victim.hp));
        lastPlayerHit=hit;return true;
    }
    private void finishShot(Session shooter,AcceptedShot accepted){finishShot(shooter,accepted,true);}
    private void finishShot(Session shooter,AcceptedShot accepted,boolean checkShield){
        var shot=accepted.packet();var profile=accepted.weapon().profile();double[] origin=shot.origin().vector(),end=shot.tracer(profile.range()),dir=shot.direction();var report=shot.report();ShotTarget target=accepted.target();
        boolean live=target!=null&&(target.player()!=null?sessions.get(target.player().address)==target.player()&&target.player().life==target.life()&&target.player().hp>0&&target.player().gameplayMode==PlayerRules.Mode.STALKER:target.copy()!=null?clones.live(target.copy())&&target.copy().health>0:world.snapshot().entities().stream().anyMatch(v->botKey(v).equals(botKey(target.bot()))&&v.health()>0));
        double range=report==null?0:shot.origin().distance(report.impact());String stage=report==null?"missing_client_update_required":!live?"miss":range>profile.range()+2?"outside_weapon_range":"hit";
        boolean hit=stage.equals("hit");if(hit||report!=null&&report.entity()==-1)end=report.impact().vector();final double[] impact=end;
        if(checkShield){var barrier=grenadeAreaScenes.shieldContact(grenadeAreas.states(),origin,end,System.currentTimeMillis());if(barrier!=null){if(shieldShots.size()>=32){lastShot=Map.of("stage","shield_queue_full","target",report==null?-2:report.entity());return;}float amount=(float)profile.bulletDamage(barrier.distance(),false,accepted.stats(),Map.of(),accepted.ammo())*Pellets.count(accepted.ammo());if(amount>0){UUID request=UUID.nameUUIDFromBytes((character(shooter)+":"+accepted.firearm()+":"+shot.seed()+":"+shot.sequence()).getBytes(java.nio.charset.StandardCharsets.UTF_8));long admitted=System.currentTimeMillis();shieldShots.addLast(new ShieldShot(shooter,accepted,barrier,amount,admitted,request,grenadeAreas.hitShield(barrier.activation().projectile(),request,amount,admitted)));return;}}}
        lastShot=Map.of("stage",stage,"authority",shooter.rust?"server-ray":"client","origin",origin,"end",end,"target",hit?target.entity():-1,"nativeEntity",report==null?-2:report.entity(),"nativeGroup",report==null?0:report.group());
        for(Session viewer:sessions.values())if(viewer.ready){int entity=viewer==shooter?0:shooter.entity;
            if(viewer!=shooter)enqueue(viewer,0,Wire.dynamic("1176115659",Wire.bytes(out->{out.writeInt(entity);out.writeBoolean(false);out.writeFloat((float)(60/profile.rpm()));})));
            Integer destination=hit?(viewer==target.player()?0:target.entity()):null;enqueue(viewer,0,GamePackets.trajectory(entity,origin,impact,destination));
        }
        int pellets=Pellets.count(accepted.ammo());if(pellets>1&&firePellets(shooter,accepted,pellets,origin,dir))return;
        if(!hit){
            if(report!=null&&report.entity()==-1&&range<=profile.range()+.1
                &&distance(origin,CharacterScale.eye(shooter.pos,shooter.posture.locomotion(),shooter.characterScale))<=3){
                double len=Math.min(profile.range(),range+.08);
                double[] worldEnd={origin[0]+dir[0]*len,origin[1]+dir[1]*len,origin[2]+dir[2]*len};
                damageSceneRay(shooter,origin,worldEnd,SceneDamage.Kind.BULLET,d->pellets*profile.bulletDamage(d,false,accepted.stats(),Map.of(),accepted.ammo())*SceneDamage.projectileMultiplier(inventories.catalog().get(accepted.weapon().factory()).properties(),accepted.ammo(),accepted.stats()));
            }
            return;
        }
        boolean head=report.group()==2;double part=report.group()==3?profile.limbMultiplier():1;Map<String,Float> stats=target.player()!=null?target.player().stats:target.copy()!=null?target.copy().state.stats:world.snapshot().entities().stream().filter(b->botKey(b).equals(botKey(target.bot()))).map(World.View::stats).findFirst().orElse(Map.of());
        float amount=(float)(profile.bulletDamage(range,head,accepted.stats(),stats,accepted.ammo())*part*woundedFactor(profile,target)*(target.bot()!=null&&"mutant".equals(killKind(target.bot().id()))?MutantDamage.bullet(inventories.catalog().get(accepted.weapon().factory()).properties(),accepted.ammo()):1));double[] impulse=GamePackets.bulletImpulse(dir,profile.damageAt(range));
        PlateShot plate=target.player()==null||head||report.group()==3?null:plateShot(profile.bulletDamage(range,false,accepted.stats(),Map.of(),accepted.ammo())*woundedFactor(profile,target),1,profile,accepted.weapon().factory(),accepted.ammo());
        Runnable apply=()->{
            if(target.player()!=null){float before=target.player().hp;if(damage(shooter,DeathSource.BULLET.lethal(lethalShot(accepted.weapon())),target.player(),amount,origin,impact,impulse,head,plate)){hits++;playerHit(shooter,target.player(),accepted,1,report.group(),range,amount,before);stopped(target.player(),amount,inventories.catalog().get(accepted.weapon().factory()).properties(),accepted.ammo());}}
            else if(target.copy()!=null){hits++;damageClone(shooter,target.copy(),amount,impact,impulse,head);}
            else damageBot(shooter,target.bot(),amount,head,impact,impulse);
        };
        // serverHit ignores terrain, so check muzzle to impact here.
        if(shooter.rust)visibleDamage(origin,impact,()->sessions.get(shooter.address)==shooter&&shooter.life==accepted.life(),apply,0);else apply.run();
    }
    private void advanceShieldShots(){
        while(!shieldShots.isEmpty()&&shieldShots.peekFirst().future().isDone()){
            var task=shieldShots.removeFirst();GrenadeAreaStore.ShieldHit result;
            try{result=task.future().join();}catch(CompletionException error){if(error.getCause() instanceof RejectedExecutionException){shieldShots.addFirst(new ShieldShot(task.shooter(),task.shot(),task.contact(),task.damage(),task.admitted(),task.request(),grenadeAreas.hitShield(task.contact().activation().projectile(),task.request(),task.damage(),task.admitted())));return;}shieldErrors++;continue;}
            if(!result.blocked()){if(!closed)finishShot(task.shooter(),task.shot(),true);continue;}
            if(result.applied())shieldBlocked++;if(closed||sessions.get(task.shooter().address)!=task.shooter()||task.shooter().life!=task.shot().life())continue;
            var packet=task.shot().packet();double[] origin=packet.origin().vector(),direction=packet.direction(),point={origin[0]+direction[0]*task.contact().distance(),origin[1]+direction[1]*task.contact().distance(),origin[2]+direction[2]*task.contact().distance()};
            lastShot=Map.of("stage","shield","authority","server-native-aabb","shield",task.contact().activation().projectile(),"remaining",result.after(),"origin",origin,"end",point);
            for(Session viewer:List.copyOf(sessions.values()))if(viewer.ready){int entity=viewer==task.shooter()?0:task.shooter().entity;if(viewer!=task.shooter())enqueue(viewer,0,Wire.dynamic("1176115659",Wire.bytes(out->{out.writeInt(entity);out.writeBoolean(false);out.writeFloat((float)(60/task.shot().weapon().profile().rpm()));})));enqueue(viewer,0,GamePackets.trajectory(entity,origin,point,null));}
        }
    }
    private static double[] WireDoubles(double[] a,double[] b){return new double[]{a[0],a[1],a[2],b[0],b[1],b[2]};}
    static double rayBox(double[] origin,double[] dir,double[] lo,double[] hi,double max){double near=0,far=max;for(int i=0;i<3;i++){if(Math.abs(dir[i])<1e-9){if(origin[i]<lo[i]||origin[i]>hi[i])return -1;continue;}double a=(lo[i]-origin[i])/dir[i],b=(hi[i]-origin[i])/dir[i];near=Math.max(near,Math.min(a,b));far=Math.min(far,Math.max(a,b));if(near>far)return -1;}return near;}
    private void finishReload(Session s){
        boolean infinite=administrator(s);
        int count=s.reloadCount;
        s.reloadCount=0;
        int ammo=s.weapon.ammo(),rounds=s.rounds+count,hand=s.handContainer;long life=s.life;UUID identity=s.firearm;
        Inventory.Address weapon=new Inventory.Address(0,hand,0);ItemStack expected=inventory(s).at(weapon);byte[] magazine=s.weapon.magazines().state(rounds);s.reloadAt=0;
        inventories.mutate(character(s),before->{
            if(!Objects.equals(before.at(weapon),expected))throw new IllegalArgumentException("reload_weapon_changed");
            Map<Inventory.Address,ItemStack> changes=new LinkedHashMap<>();int remaining=infinite?0:s.weapon.fullReload()?1:count;
            for(var e:before.items().entrySet())if(e.getKey().aggregate()==1&&e.getValue().id()==ammo&&remaining>0){int used=Math.min(remaining,e.getValue().count());changes.put(e.getKey(),e.getValue().count(e.getValue().count()-used));remaining-=used;}
            if(remaining!=0)throw new IllegalArgumentException("reload_ammunition_changed");changes.put(weapon,expected.state(magazine));return before.replace(changes,count);
        },plan->{
            if(closed||sessions.get(s.address)!=s)return;
            if(s.life!=life||s.handContainer!=hand||!Objects.equals(s.firearm,identity)){inventoryChanged(s,plan,()->{});return;}
            s.rounds=rounds;refreshReserve(s);for(var e:plan.changes().entrySet())enqueue(s,0,InventoryPackets.point(0,-1,e.getKey(),e.getValue()));syncAmmo(s);enqueue(s,0,Wire.dynamic("365014982",new byte[0]));
        },error->{if(!closed&&sessions.get(s.address)==s){enqueue(s,0,Wire.dynamic("365014982",new byte[0]));syncAmmo(s);enqueue(s,0,GamePackets.chat(error));}});
    }
    private void reload(Session s,int requested){
        if(quietZone(s))return;
        if(s.weapon!=null&&s.weapon.jamming().jammed()){startUnjam(s);return;}
        lastReload=Map.of("name",s.grant.name(),"requested",requested,"rounds",s.rounds,"capacity",s.weapon==null?0:s.weapon.capacity(),"reserve",s.reserve,"holstered",s.holstered,"busy",inventories.busy(character(s)),"pending",s.reloadAt!=0);
        if(s.physicalPending||physicalActive(s)||s.weapon==null||s.hp<=0||s.holstered||s.handOverride!=null||inventories.busy(character(s))||s.reloadAt!=0||s.launcherReload!=null||s.unjamming!=null||s.unjammingPending)return;
        var compatible=s.weapon.profile().ammunition();
        var inventory=inventory(s);
        int selected=selectReloadAmmo(inventory.items(),compatible,s.weapon.ammo(),s.rounds,requested,administrator(s));
        if(selected==0)return;
        if(selected!=s.weapon.ammo()&&s.rounds>0){
            int hand=s.handContainer;
            long life=s.life;
            UUID firearm=s.firearm;
            var address=new Inventory.Address(0,hand,0);
            inventories.unloadWeapon(character(s),address,plan->inventoryChanged(s,plan,()->{
                if(sessions.get(s.address)==s&&s.life==life&&s.handContainer==hand&&Objects.equals(s.firearm,firearm))
                    reload(s,selected);
            }),error->enqueue(s,0,GamePackets.chat(error)));
            return;
        }
        if(s.rounds>=s.weapon.capacity())return;
        if(selected!=s.weapon.ammo()){inventories.weapon(character(s),s.handContainer,selected,weapon->{if(sessions.get(s.address)!=s)return;s.baseWeapon=weapon;s.weapon=tunedWeapon(weapon);s.firearm=weapon.identity();s.rounds=weapon.rounds();refreshReserve(s);startReload(s);},error->enqueue(s,0,GamePackets.chat(error)));}else{refreshReserve(s);startReload(s);}
    }
    static int selectReloadAmmo(Map<Inventory.Address,ItemStack> items,List<Integer> compatible,int loaded,int rounds,int requested,boolean infinite){
        if(requested!=0){
            return compatible.contains(requested)&&(infinite||carriedAmmo(items,id->id==requested)>0)?requested:0;
        }
        if(compatible.contains(loaded)&&(infinite||carriedAmmo(items,id->id==loaded)>0))return loaded;
        if(rounds>0)return 0;
        if(infinite)return compatible.isEmpty()?0:compatible.get(0);
        Set<Integer> carried=new HashSet<>();
        for(var entry:items.entrySet())if(entry.getKey().aggregate()==1)carried.add(entry.getValue().id());
        for(int ammo:compatible)if(carried.contains(ammo))return ammo;
        return 0;
    }
    private void startReload(Session s){
        int available=s.weapon.capacity()-s.rounds;
        int reserve=carriedAmmo(inventory(s).items(),id->id==s.weapon.ammo());
        int count=administrator(s)?available:s.weapon.fullReload()?(reserve>0?available:0):Math.min(available,reserve);
        if(count<=0)return;
        var profile=s.weapon.profile();
        var timing=profile.reloadTiming(s.rounds,count);
        if(timing.complete()<=0||timing.complete()>120||timing.visual()>120||timing.interrupt()>120)
            throw new IllegalArgumentException("reload_duration");
        s.reloadCount=count;
        s.reloadAt=System.nanoTime()+(long)(timing.complete()*1_000_000_000d);
        s.animation.reload(timing.visual());
        boolean empty=s.rounds==0;
        enqueue(s,0,Wire.dynamic("990569665",Wire.bytes(out->{
            out.writeUTF("reload");
            out.writeFloat(timing.visual());
            out.writeBoolean(empty);
            out.writeBoolean(false);
            out.writeUTF("reload");
        })));
        for(Session viewer:sessions.values())if(viewer.ready)enqueue(viewer,0,
                PlayerAnimationPackets.reload(viewer==s?0:s.entity,timing,s.weapon.ammo(),count,empty,profile.reloadSoundTimeline()));
    }
    private void loadout(Session s){vitals(s);enqueue(s,0,GamePackets.attributes(tick,0,equipment(s)));inventorySnapshot(s,0);syncLoadoutHand(s);}
    private byte[] weaponInventoryPoint(Session s){
        if(s.weapon==null)return new byte[0];
        var address=new Inventory.Address(0,s.handContainer,0);
        return InventoryPackets.point(0,-1,address,inventory(s).at(address));
    }
    private void syncAmmoCounter(Session s){
        enqueue(s,0,GamePackets.counter(s.weapon!=null&&!s.holstered&&s.handOverride==null?s.rounds:0));
    }
    private void syncAmmo(Session s){
        byte[] stack=weaponInventoryPoint(s);
        if(stack.length!=0)enqueue(s,0,stack);
        syncAmmoCounter(s);
    }
    private record MapMarker(String name,int x,int z,short yaw,boolean teammate){}
    private record OnlinePlayer(String name,String faction){}
    private record PlayerMapSnapshot(int radius,int nearby,List<OnlinePlayer> online,List<MapMarker> markers){}

    private static PlayerSquads.Player squadPlayer(Session s){
        return new PlayerSquads.Player(s.incarnation,s.grant.name());
    }
    private Session socialTarget(String name){
        return sessions.values().stream().filter(p->p.ready&&p.grant.name().equalsIgnoreCase(name)).findFirst()
            .orElseThrow(()->new IllegalArgumentException("Игрок не в сети."));
    }
    private boolean nativeSocial(Session s,int id,byte[] body)throws IOException{
        switch(id){
            case 1384,NativeSocialPackets.INVITE,NativeSocialPackets.ACCEPT,NativeSocialPackets.LEAVE,NativeSocialPackets.KICK,NativeSocialPackets.DISSOLVE,NativeSocialPackets.SUGGEST,
                NativeSocialPackets.JOIN,NativeSocialPackets.JOIN_ANSWER,NativeSocialPackets.WAYPOINT_ADD,NativeSocialPackets.WAYPOINT_REMOVE->{}
            default->{return false;}
        }
        if(!s.ready)return true;
        var input=Wire.input(body);
        if(id==1384){
            String name=input.readUTF();
            if(input.available()!=0||name.length()>96)throw new IOException("invalid_public_profile");
            Session target=name.isEmpty()?s:sessions.values().stream()
                .filter(p->p.ready&&p.grant.name().equalsIgnoreCase(name)).findFirst().orElse(null);
            if(target==null){
                enqueue(s,0,GamePackets.chat("Игрок уже вышел с сервера."));
                return true;
            }
            try{
                enqueue(s,0,Wire.dynamic("306768345",profileRecord(s,target,name.isEmpty()?s.grant.name():name)));
            }catch(Exception failure){throw new IOException("native_public_profile",failure);}
            return true;
        }
        try{
            var player=squadPlayer(s);long now=System.nanoTime(),wall=System.currentTimeMillis();
            switch(id){
                case NativeSocialPackets.INVITE->{
                    Session target=socialTarget(FriendPackets.name(body));
                    long squad=squads.invite(player,squadPlayer(target),now);
                    enqueue(target,0,NativeSocialPackets.invitation(squad,player.name(),Factions.nativeName(s.faction),wall));
                }
                case NativeSocialPackets.ACCEPT->{
                    long squad=input.readLong();
                    if(input.available()!=0)throw new IOException("invalid_squad_accept");
                    squads.accept(player,squad,now);
                }
                case NativeSocialPackets.LEAVE->{if(input.available()!=0)throw new IOException("invalid_squad_leave");squads.leave(player);}
                case NativeSocialPackets.KICK->{
                    Session target=socialTarget(FriendPackets.name(body));boolean member=squads.members(player).contains(target.incarnation);
                    squads.kick(player,squadPlayer(target));
                    if(member)enqueue(target,0,NativeSocialPackets.kicked(player.name(),wall));
                }
                case NativeSocialPackets.DISSOLVE->squads.dissolve(player);
                case NativeSocialPackets.SUGGEST->{
                    Session target=socialTarget(FriendPackets.name(body));
                    var leader=squads.suggest(player,squadPlayer(target));
                    enqueue(socialTarget(leader.name()),0,NativeSocialPackets.suggestion(player.name(),target.grant.name(),wall));
                }
                case NativeSocialPackets.JOIN->{
                    var leader=squads.askToJoin(player,squadPlayer(socialTarget(FriendPackets.name(body))),now);
                    enqueue(socialTarget(leader.name()),0,NativeSocialPackets.joinRequest(player.name(),wall));
                }
                case NativeSocialPackets.JOIN_ANSWER->{
                    var answer=FriendPackets.answer(body);Session target=socialTarget(answer.name());
                    squads.answerJoin(player,squadPlayer(target),answer.accepted(),now);
                    if(!answer.accepted())enqueue(target,0,GamePackets.chat(player.name()+" отклонил(а) вашу заявку в отряд."));
                }
                case NativeSocialPackets.WAYPOINT_ADD->{
                    String title=FriendPackets.text(input);float x=input.readFloat(),y=input.readFloat(),z=input.readFloat();
                    if(input.available()!=0||!Float.isFinite(x)||!Float.isFinite(y)||!Float.isFinite(z))throw new IOException("invalid_squad_waypoint");
                    squads.addWaypoint(player,title,x,y,z);
                }
                case NativeSocialPackets.WAYPOINT_REMOVE->{
                    int point=input.readInt();if(input.available()!=0)throw new IOException("invalid_squad_waypoint");
                    squads.removeWaypoint(player,point);
                }
            }
        }catch(IllegalArgumentException error){
            messageBox(s,true,error.getMessage());
            if(squads.roster(squadPlayer(s),System.nanoTime())==null)enqueue(s,0,NativeSocialPackets.clear());
        }
        return true;
    }

    private Session online(UUID character){
        for(Session s:sessions.values())if(s.ready&&character(s).equals(character))return s;
        return null;
    }
    private boolean isOnline(UUID character){return online(character)!=null;}
    /** Older Java clients show everybody online instead of their friends: they get the requests, not the list changes. */
    private void friendUpdate(UUID to,byte[] frame){Session s=online(to);if(s!=null&&(s.rust||s.ownFriends))enqueueOrRetire(s,frame);}
    private void friendRow(UUID to,UUID about,FriendPackets.Relation relation){
        var row=friends.row(about,relation,this::isOnline);if(row==null)return;
        friendUpdate(to,FriendPackets.relation(row.name(),row.alliance(),relation));
        if(row.seen()!=0&&relation!=FriendPackets.Relation.NONE)friendUpdate(to,FriendPackets.online(row.name(),row.seen()));
    }
    private void friendsJoined(Session s){
        UUID me=character(s);friends.seen(me,s.grant.name(),Factions.nativeName(s.faction),System.currentTimeMillis());
        for(UUID friend:friends.of(me))friendUpdate(friend,FriendPackets.online(s.grant.name(),0));
        for(UUID from:friends.incoming(me).stream().limit(3).toList())enqueue(s,0,NativeSocialPackets.friendRequest(friends.person(from).name(),System.currentTimeMillis()));
    }
    private void friendsLeft(Session s){
        if(friends==null||isOnline(character(s)))return;
        long now=System.currentTimeMillis();UUID me=character(s);friends.seen(me,s.grant.name(),Factions.nativeName(s.faction),now);
        for(UUID friend:friends.of(me))friendUpdate(friend,FriendPackets.online(s.grant.name(),now));
    }
    /** Friend list and "find player". The Rust client puts its own suffix behind the request: the rest is ignored. */
    private boolean friendsRequest(Session s,byte[] body)throws IOException{
        if(body.length<6)return false;var request=MailPackets.request(body);byte[] out;int type;
        switch(request.type()){
            case FriendPackets.LIST->{type=FriendPackets.LIST_REPLY;out=FriendPackets.list(friends.rows(character(s),this::isOnline));}
            case FriendPackets.SEARCH->{
                UUID id=friendNamed(FriendPackets.text(request.in()));type=FriendPackets.SEARCH_REPLY;
                out=FriendPackets.found(id==null?null:friends.row(id,FriendPackets.Relation.NONE,this::isOnline));
            }
            default->{return false;}
        }
        enqueue(s,0,Wire.dynamic(MailPackets.CB_REPLY,MailPackets.reply(request.seq(),type,out)));return true;
    }
    /** Also players who were here before the friend list existed. */
    private UUID friendNamed(String name){
        UUID id=friends.find(name);if(id!=null)return id;
        var known=post.person(name);if(known==null)return null;
        friends.seen(known.getKey(),known.getValue(),Factions.nativeName("stalker"),1);return known.getKey();
    }
    private boolean friendPacket(Session s,int id,byte[] body)throws IOException{
        if(id!=FriendPackets.ADD&&id!=FriendPackets.REMOVE&&id!=FriendPackets.ANSWER)return false;
        if(!s.ready)return true;
        var answer=id==FriendPackets.ANSWER?FriendPackets.answer(body):new FriendPackets.Answer(FriendPackets.name(body),true);
        UUID me=character(s),other=friendNamed(answer.name());
        try{
            if(other==null)throw new IllegalArgumentException("Игрок не найден.");
            boolean now=false;
            switch(id){
                case FriendPackets.ADD->{
                    now=friends.add(me,other);
                    if(!now){
                        friendRow(me,other,FriendPackets.Relation.REQUESTED);friendRow(other,me,FriendPackets.Relation.REQUESTER);
                        Session target=online(other);if(target!=null)enqueueOrRetire(target,NativeSocialPackets.friendRequest(s.grant.name(),System.currentTimeMillis()));
                        return true;
                    }
                }
                case FriendPackets.ANSWER->now=friends.answer(me,other,answer.accepted());
                default->friends.remove(me,other);
            }
            var relation=now?FriendPackets.Relation.FRIEND:FriendPackets.Relation.NONE;
            friendRow(me,other,relation);friendRow(other,me,relation);
        }catch(IllegalArgumentException refused){
            // The client shows its own guess until it hears the real relation.
            var known=other==null?null:friends.rows(me,this::isOnline).stream().filter(row->row.name().equalsIgnoreCase(answer.name())).findFirst().orElse(null);
            friendUpdate(me,FriendPackets.relation(known==null?answer.name():known.name(),known==null?"":known.alliance(),known==null?FriendPackets.Relation.NONE:known.relation()));
            messageBox(s,true,refused.getMessage());
        }
        return true;
    }

    private void advanceNativeSquad(Session s,long now){
        var roster=squads.roster(squadPlayer(s),now);
        if(!Objects.equals(s.nativeSquad,roster)){
            Long previous=s.nativeSquad==null?null:s.nativeSquad.id();
            Long current=roster==null?null:roster.id();
            if(!Objects.equals(previous,current)){
                if(speak!=null&&previous!=null)speak.leave(character(s),"party-"+previous);
                int revision=++tick;
                var attributes=Map.of(Factions.PARTY_ATTRIBUTE,Factions.partyAttribute(current));
                for(Session viewer:new ArrayList<>(sessions.values()))if(viewer.ready)
                    enqueueOrRetire(viewer,GamePackets.attributes(revision,viewer==s?0:s.entity,attributes));
            }
            if(roster==null)enqueue(s,0,NativeSocialPackets.clear());
            else{
                var members=new ArrayList<NativeSocialPackets.Member>();
                for(var member:roster.members()){
                    Session active=socialTarget(member.name());
                    members.add(new NativeSocialPackets.Member(member.name(),Factions.nativeName(active.faction),members.size()));
                }
                enqueue(s,0,NativeSocialPackets.roster(roster.id(),roster.leader(),s.loginProtocol,locationName.current(),members,roster.invited()));
            }
            s.nativeSquad=roster;
            s.nativeSquadPositions=List.of();
            s.nextNativeSquadPositions=0;
        }
        var points=squads.waypoints(s.incarnation);
        if(!points.equals(s.nativeWaypoints)){enqueue(s,0,NativeSocialPackets.waypoints(points));s.nativeWaypoints=points;}
        if(roster==null||now<s.nextNativeSquadPositions||s.lanes[0].queued.size()>32)return;
        s.nextNativeSquadPositions=now+250_000_000L;
        var positions=new ArrayList<NativeSocialPackets.Position>();
        for(var member:roster.members()){ // with the own row: without it the client draws it as dying
            Session active=socialTarget(member.name());
            positions.add(new NativeSocialPackets.Position(member.name(),(float)active.pos[0],(float)active.pos[2],active.yaw,active.maxHp>0?active.hp/active.maxHp:0,active.knock.down()));
        }
        if(!positions.equals(s.nativeSquadPositions)){
            enqueue(s,0,NativeSocialPackets.positions(positions));s.nativeSquadPositions=positions;
        }
    }
    private void mapPlayersCommand(Session s,List<String> args){
        if(args.size()>2)throw new IllegalArgumentException("/mapplayers [all | squad]");
        if(args.size()==2)s.mapSquadOnly=switch(args.get(1).toLowerCase(Locale.ROOT)){
            case "all"->false;
            case "squad"->true;
            default->throw new IllegalArgumentException("/mapplayers [all | squad]");
        };
        s.nextNearby=0;
        enqueue(s,0,GamePackets.chat(s.mapSquadOnly?"На карте показывается только ваш отряд.":"На карте показываются все игроки."));
    }
    private void nearbyCommand(Session s,List<String> args){
        String usage="/nearby <радиус от 1 до 512 м>";
        if(args.size()>2)throw new IllegalArgumentException(usage);
        if(args.size()==2){
            int radius;
            try{radius=Integer.parseInt(args.get(1));}catch(NumberFormatException invalid){throw new IllegalArgumentException(usage);}
            if(radius<1||radius>512)throw new IllegalArgumentException(usage);
            s.nearbyRadius=radius;s.nextNearby=0;
        }
        enqueue(s,0,GamePackets.chat("Игроков рядом: "+countNearby(s)+" · "+s.nearbyRadius+" м"));
    }
    private int countNearby(Session s){
        int count=1; // The radar includes the local player.
        double radiusSquared=(double)s.nearbyRadius*s.nearbyRadius;
        for(Session other:sessions.values())if(other!=s&&other.ready){
            double x=other.pos[0]-s.pos[0],y=other.pos[1]-s.pos[1],z=other.pos[2]-s.pos[2];
            if(x*x+y*y+z*z<=radiusSquared)count++;
        }
        return count;
    }
    private void updateWeight(Session s,long now){
        if(now<s.nextWeigh)return;
        s.nextWeigh=now+500_000_000L;
        var current=inventory(s);
        float bonus=effectStats(s,s.effects,System.currentTimeMillis()).getOrDefault("max_weight_bonus",0f);
        try{
            if(s.weighing!=null){
                if(!s.weighing.isDone())return;
                var load=s.weighing.get();s.weighing=null;
                if(s.measured==current&&bonus==s.measuredBonus){
                    boolean disabled=s.overloadDisabled;
                    var effective=load.effective(disabled);
                    s.overload=Overload.of(effective.carried(),effective.limit());
                    enqueueOrRetire(s,Wire.frame(505,Wire.bytes(out->{
                        out.writeFloat(effective.carried());out.writeFloat(effective.limit());
                        out.writeFloat(effective.factor());out.writeBoolean(disabled);
                    })));
                }
            }
            if(s.measured!=current||bonus!=s.measuredBonus){
                s.weighing=inventories.weight(current,bonus);s.measured=current;s.measuredBonus=bonus;
            }
        }catch(Exception failure){
            s.weighing=null;s.measured=null;s.nextWeigh=now+5_000_000_000L;
            System.err.println("inventory_weight_failed: "+failure);
        }
    }
    /** The party is drawn by the client itself. */
    private void mapPlayers(Session s){
        var team=squads.members(squadPlayer(s));
        var rows=new ArrayList<BaseScreens.PlayerMarker>();
        if(!s.mapSquadOnly)for(Session other:sessions.values())if(other!=s&&other.ready&&!team.contains(other.incarnation)&&rows.size()<32)
            rows.add(new BaseScreens.PlayerMarker(other.entity,other.grant.name(),Factions.normalize(other.faction),(int)Math.round(other.pos[0]),(int)Math.round(other.pos[1]),(int)Math.round(other.pos[2])));
        if(rows.equals(s.playerMarkers))return;
        var ids=rows.stream().map(BaseScreens.PlayerMarker::entity).collect(java.util.stream.Collectors.toSet());
        if(s.playerMarkers.stream().anyMatch(old->!ids.contains(old.entity())))traderMarkers(s);
        s.playerMarkers=List.copyOf(rows);
        if(!rows.isEmpty())enqueue(s,0,Wire.dynamic("1854024871",BaseScreens.players(rows)));
    }
    private void advanceNearby(Session s,long now){
        if(now<s.nextNearby||s.lanes[0].queued.size()>32)return;
        s.nextNearby=now+250_000_000L;
        int nearby=countNearby(s);
        if(s.radarPlayers!=nearby||now>=s.nextRadarRefresh){
            enqueue(s,0,NativeSocialPackets.radarPlayers(nearby));
            s.radarPlayers=nearby;
            // The stock radar clears the cell after 100 client ticks without a packet.
            s.nextRadarRefresh=now+2_000_000_000L;
        }
        if(s.rust&&now>=s.nextPlayerMarkers){s.nextPlayerMarkers=now+1_000_000_000L;mapPlayers(s);}
        if(!s.nearbyCapable)return;
        var team=squads.members(squadPlayer(s));
        String faction=Factions.nativeName(s.faction);
        var online=new ArrayList<OnlinePlayer>();
        var markers=new ArrayList<MapMarker>();
        for(Session other:sessions.values())if(other.ready){
            online.add(new OnlinePlayer(other.grant.name(),Factions.nativeName(other.faction)));
            if(other==s)continue;
            boolean teammate=team.contains(other.incarnation);
            if(!s.mapSquadOnly||teammate)markers.add(new MapMarker(other.grant.name(),
                (int)Math.round(other.pos[0]),(int)Math.round(other.pos[2]),(short)Math.round(other.yaw),
                teammate||areaRelations.friendly(faction,Factions.nativeName(other.faction))));
        }
        online.sort(Comparator.comparing(OnlinePlayer::name,String.CASE_INSENSITIVE_ORDER));
        markers.sort(Comparator.comparing(MapMarker::name));
        // Version 1 carries small lists and an old byte-sized count for older clients.
        var snapshot=new PlayerMapSnapshot(s.nearbyRadius,Math.min(32,nearby),
            List.copyOf(online.subList(0,Math.min(32,online.size()))),
            List.copyOf(markers.subList(0,Math.min(32,markers.size()))));
        if(snapshot.equals(s.mapSnapshot))return;
        enqueue(s,0,Wire.dynamic("szmods.bridge.NearbyPlayers",Wire.bytes(out->{
            out.writeByte(s.ownFriends?3:s.rosterFactions?2:1);out.writeShort(snapshot.radius());out.writeByte(snapshot.nearby());
            out.writeByte(snapshot.online().size());for(var player:snapshot.online()){out.writeUTF(player.name());if(s.rosterFactions||s.ownFriends)out.writeUTF(player.faction());}
            out.writeByte(snapshot.markers().size());for(var marker:snapshot.markers()){
                out.writeUTF(marker.name());out.writeInt(marker.x());out.writeInt(marker.z());
                out.writeShort(marker.yaw());out.writeBoolean(marker.teammate());
            }
        })));
        s.mapSnapshot=snapshot;
    }
    private void advanceLocationName(){
        if(locationNameSave==null||!locationNameSave.isDone())return;
        Session requester=locationNameRequester;locationNameRequester=null;
        boolean saved=locationName.publish();
        boolean failed=locationNameSave.isCompletedExceptionally();locationNameSave=null;
        if(saved)for(Session other:new ArrayList<>(sessions.values()))if(other.ready)
            enqueueOrRetire(other,Wire.concat(GamePackets.context(other.loginProtocol,locationName.current(),hasNearVoice(other),winter),GamePackets.locationNames(locationName.current())));
        if(sessions.get(requester.address)==requester)
            enqueue(requester,0,GamePackets.chat(failed?"Не удалось сохранить название локации.":"Локация: "+locationName.current()));
    }
    private void publishMovementTick(Session session){
        byte[] current=movementConfiguration(session);
        boolean changed=!Arrays.equals(current,session.lastMovementConfigurationSent);
        enqueue(session,0,packets.tick(tick,session.clientTick,changed?current:null));
        if(changed){session.lastMovementConfigurationSent=current;fullMovementTicks++;}
        else shortMovementTicks++;
    }
    private void step(long now)throws Exception{tick++;ownerSteps++;advanceEjection(System.currentTimeMillis());advanceStorm(System.currentTimeMillis());advanceDeliveries(System.currentTimeMillis());advanceLocationName();advanceMedicines(now);advanceAlliance();advanceWorldItems();var ambientTargets=sessions.values().stream().filter(s->s.ready).map(s->new ZombieHorde.Target(character(s),point(s.pos),Math.max(.3,CharacterScale.height(s.posture.locomotion(),s.characterScale)-.15),s.hp>0&&!s.respawning,s.teleport!=null)).toList();zombies.tick(ambientTargets);living.emission(ejection.active(),now);living.tick(ambientTargets,now);advanceStormEvents();market.advance(now);advanceEnergy(System.currentTimeMillis());advancePlates();advanceArtefactCharge(System.nanoTime());if(reputation!=null)reputation.tick(System.currentTimeMillis());if(friends!=null)friends.tick(System.currentTimeMillis());advanceLoot();advanceContracts();worldEvents.tick(readySessions(),v->{Session s=(Session)v;return s.hp>0&&!s.respawning&&s.teleport==null?s.pos:null;},this::eventSites,living.denRadius(),(v,frame)->enqueue((Session)v,0,frame),System.currentTimeMillis());advanceGreenZones(System.currentTimeMillis());advanceBaseSounds();advanceFootsteps(now);if(tick%40==0)markLastOnes();if(tick%20==0){for(Session worn:sessions.values()){flushBinding(worn);flushWear(worn,false);}if(market.available())delivered(post.tick(System.currentTimeMillis()).toArray(PostOffice.Letter[]::new));}advanceHordeCombat(now);advanceVehicles(now);advanceGrenadeUses(now);pollGrenades();for(var change:drones.expire(now))emitFpv(change.drone(),change.event());for(var expired:corpses.expire(now))corpseDespawn(expired);environment.pollExpiry();var globalEnvironment=environment.state();if(environment.settingsRevision()!=environmentRevision||now>=nextEnvironmentClock){environmentRevision=environment.settingsRevision();nextEnvironmentClock=now+5_000_000_000L;byte[] clockFrame=clockFrames(environment.clockAnchor(),System.currentTimeMillis());for(Session ready:sessions.values())if(ready.ready)enqueue(ready,0,clockFrame);}if(now>=nextLocationFlush){locations.flush();nextLocationFlush=now+1_000_000_000L;}simulationCorpses();for(Session s:new ArrayList<>(sessions.values())){if(sessions.get(s.address)!=s)continue;if(s.ready){var strike=s.swing;if(strike!=null){
                if(now>=strike.expires())s.swing=null;
                else if(!s.sceneSwingResolved&&now>=strike.ready()+150_000_000L){
                    s.sceneSwingResolved=true;
                    if(s.hp>0&&!s.holstered&&s.teleport==null&&meleeHand(s,strike.kind())
                        &&meleeWeapon(s,strike.kind())==strike.weapon())damageSceneMelee(s,strike);
                }
            }advanceNativeSquad(s,now);advanceNearby(s,now);String editorReply=s.editor.poll();if(editorReply!=null)enqueue(s,0,GamePackets.chat(editorReply));}if(s.environmentSave!=null&&s.environmentSave.isDone()){try{var saved=s.environmentSave.join();enqueue(s,0,GamePackets.chat(s.weatherCommand?"Глобальная погода изменена: "+saved.weather().wireName():"Глобальное время изменено: "+saved.dayTime()+" ticks."));}catch(CompletionException failure){enqueue(s,0,GamePackets.chat("environment_save_failed"));}s.environmentSave=null;}if(s.authentication!=null&&s.authentication.isDone()){
            try{LocalAccounts.Grant grant=s.authentication.join();s.authentication=null;beginWorldJoin(s,grant,s.loginProtocol);}catch(Exception error){rejected++;sessionError(s,"join_preparation_failed",error);continue;}
        }if(sessions.get(s.address)!=s)continue;if(s.accountPreparation!=null&&s.accountPreparation.isDone()){
            try{if(!s.accountPreparation.join())throw new IllegalArgumentException("character_deleted_or_deleting");s.accountPreparation=null;beginInventoryWorldJoin(s);}catch(Exception error){rejected++;sessionError(s,"join_preparation_failed",error);continue;}
        }if(s.locationLease!=null&&s.locationProtocol!=null&&s.locationLease.isDone()&&s.inventoryPreparation!=null&&s.inventoryPreparation.isDone()){
            try{s.inventoryPreparation.join();s.inventoryPreparation=null;s.locationLease.join();UUID protocol=s.locationProtocol;s.locationProtocol=null;beginPreparedWorldJoin(s,s.grant,protocol);}catch(Exception error){rejected++;sessionError(s,"join_preparation_failed",error);continue;}
        }if(s.grant!=null)for(var emission:environmentAccess.poll(s.environmentClient,playerRules.editor(character(s),worldEditors),tick,s.lanes[1].queued.size()<16&&s.lanes[1].sent.size()<32)){enqueue(s,emission.lane(),emission.bytes());}advanceScale(s,now);advanceRespawnState(s);advancePlacement(s,now);if(!s.ready&&s.inventoryReady&&s.positioned)completeJoin(s);advanceSpawn(s,now);advanceSceneConfiguration(s);advancePortal(s,now);advanceTeleport(s,now);if(sessions.get(s.address)!=s)continue;
        if(s.warpRead!=null&&s.warpRead.isDone()){
            var read=s.warpRead;s.warpRead=null;
            try{World.Vec target=read.join();if(s.life!=s.warpReadLife||s.hp<=0||s.respawning||s.teleport!=null)throw new IllegalArgumentException("warp_request_expired");if(target==null)throw new IllegalArgumentException("warp_not_found");teleport(s,new TeleportCommands.Request(target,null,false),"\u0422\u0435\u043b\u0435\u043f\u043e\u0440\u0442\u0430\u0446\u0438\u044f \u043d\u0430 \u0432\u0430\u0440\u043f "+s.warpReadName);}
            catch(Exception error){Throwable cause=error instanceof CompletionException&&error.getCause()!=null?error.getCause():error;enqueue(s,0,GamePackets.chat(cause.getMessage()==null?"warp_read_failed":cause.getMessage()));}
        }
        if(s.warpSave!=null&&s.warpSave.isDone()){try{s.warpSave.join();enqueue(s,0,GamePackets.chat(s.warpReply));}catch(Exception error){enqueue(s,0,GamePackets.chat("warp_save_failed"));}s.warpSave=null;}if(s.spawnSave!=null&&s.spawnSave.isDone()){try{s.spawnSave.join();enqueue(s,0,GamePackets.chat("Точка спавна сохранена."));}catch(Exception failed){enqueue(s,0,GamePackets.chat("Не удалось сохранить точку спавна."));}s.spawnSave=null;}
        if(now-s.last>ReliableRetryTiming.idleLimit(s.ready,s.address.getAddress().isLoopbackAddress())&&!s.localReceiverStillBound(now)){remove(s,s.ready?"transport_timeout":"handshake_timeout");continue;}try{
            if(s.ready){updateWeight(s,now);scanArtefacts(s,now);advanceItemDrops(s,now);advanceInventoryTransfers(s,now);advanceNativeGrants(s);advanceWeaponActions(s);advanceVisualHand(s,now);if(s.hp<=0&&s.deadUntil!=0&&now-s.deadUntil>=0&&!s.respawning&&!inventories.busy(character(s))&&!vitalsPending(character(s))){if(s.teleport!=null)s.teleport.respawnRequested=true;else beginRespawn(s);}streamChunks(s);bots(s);cloneInterest(s);playerPoses(s);if(!s.respawning){advanceKnockdown(s);effectTick(s,now);staminaTick(s,now);}advanceUnjam(s,now);if(s.reloadAt!=0&&now>=s.reloadAt&&!inventories.busy(character(s)))finishReload(s);advanceLauncherReload(s,now);publishMovementTick(s);}if(s.ready&&!s.respawning&&locations.healthy())observePlayer(s);
        }catch(IllegalStateException e){sessionError(s,"session_update_failed",e);}}
        advanceMines(now);advanceFires(now);
        anomaliesTick();
        // Complete session mutations before capturing each player visual state once.
        Map<UUID,szserver.world.World.Vec> targets=new HashMap<>();for(Session s:sessions.values())if(s.ready&&s.hp>0&&!s.respawning&&s.teleport==null)targets.put(character(s),point(s.pos));living.observers(targets);if(living.baited())targets.putAll(living.prey(world.snapshot().entities()));world.publishPlayers(targets);
        Map<UUID,szserver.world.ActorMinePlayer> pressure=new HashMap<>();for(Session s:sessions.values())if(s.ready&&s.hp>0&&!s.respawning&&s.teleport==null&&s.pos[1]>=0&&s.pos[1]<=255)pressure.put(character(s),new szserver.world.ActorMinePlayer(character(s),s.incarnation,s.life,point(s.pos),s.stats,true,s.gameplayMode!=PlayerRules.Mode.STALKER,s.posture.locomotion()));world.publishMinePlayers(pressure);pollMines();
        List<PlayerReplication.State> playerStates=sessions.values().stream().filter(s->s.ready).map(s->new PlayerReplication.State(s.entity,s.pos,s.yaw,s.pitch,animation(s))).toList();
        for(Session s:new ArrayList<>(sessions.values())){
            if(sessions.get(s.address)!=s)continue;
            try{
                if(s.ready){
                    advanceVoice(s);rustWeather(s,System.currentTimeMillis());
                    Lane output=s.lanes[0];
                    if(output.queued.size()>32||output.sent.size()>=WINDOW){replicationDeferred++;}
                    else{
                        var delivery=s.replication.prepare(tick,s.entity,playerStates);
                        if(delivery!=null){int fragments=(delivery.frame().length+FRAGMENT-1)/FRAGMENT;
                            if(output.queued.size()+fragments<=MAX_QUEUE){enqueue(s,0,delivery.frame());delivery.accepted().run();replicationFrames++;replicationRecords+=delivery.records();replicationBytes+=delivery.frame().length;}
                            else replicationDeferred++;
                        }
                    }
                }
            }catch(IllegalStateException failure){sessionError(s,"replication_failed",failure);}
        }
        // A failed flush can retire a source and enqueue its despawn. All movement
        // frames must precede that despawn, including frames for later viewers.
        for(Session s:new ArrayList<>(sessions.values())){
            if(sessions.get(s.address)!=s)continue;
            try{flush(s,now);}catch(IOException failure){sessionError(s,"transport_flush_failed",failure);}
        }
        pruneBotEntities();advancePlayerStates();pruneCharacterSessions(Long.MAX_VALUE);var m=new LinkedHashMap<String,Object>();if(newYearTree!=null)m.put("newYearTree",newYearTree.status());if(speak!=null)m.put("voice",speak.status());m.put("signals",signals==null?Map.of("error",signalError):signals.status());m.put("greenZones",Map.of("refused",baseShotsRefused));m.put("deliveries",deliveries==null?Map.of("error",visitorError):deliveries.status());if(grinch!=null)m.put("grinch",grinch.describe(System.currentTimeMillis()));m.put("fallsCaught",fallsCaught);m.put("lastOnesShown",lastMarks);if(fighters!=null){var f=new TreeMap<>(fighters.metrics());f.put("playerHits",fighterHits);m.put("fighters",f);}if(border!=null)m.put("border",border.metrics());m.put("knockdown",Map.of("down",sessions.values().stream().filter(s->s.knock.down()).count(),"falls",knockdowns,"lifted",knockLifted,"injected",knockInjected,"items",knockItems.keySet()));m.put("handsFollowed",handsFollowed);m.put("worldItems",Map.of("simulation",worldItems.metrics(),"dropped",itemDropped,"collected",itemCollected,"failures",itemFailures,"requests",itemRequests,"boltThrows",boltThrows,"boltTriggers",boltTriggers,"lastError",lastItemFailure,"dropQueue",itemDrops.metrics()));m.put("characterSessions",characterSessions.metrics());m.put("replicatedBots",botEntities.size());m.put("anomalies",Map.of("simulation",anomalies.metrics(),"queryErrors",anomalyErrors,"queryPending",anomalyQuery!=null,"velocityAcknowledgements",anomalyVelocityEchoes));m.put("mines",Map.of("explosions",mineExplosions,"hits",mineHits,"pollErrors",minePollErrors));m.put("playerReplication",Map.of("frames",replicationFrames,"records",replicationRecords,"bytes",replicationBytes,"deferred",replicationDeferred,"baselines",sessions.values().stream().mapToInt(s->s.replication.retained()).sum(),"maxRecordsPerFrame",64));m.put("physicalReload",Map.of("accepted",physicalAccepted,"denied",physicalDenied,"duplicates",physicalDuplicates,"queued",sessions.values().stream().mapToLong(s->s.weaponActions.physicalCount()).sum(),"active",sessions.values().stream().filter(this::physicalActive).count()));m.put("weaponActions",Map.of("queued",sessions.values().stream().mapToInt(s->s.weaponActions.size()).sum(),"rejected",sessions.values().stream().mapToLong(s->s.weaponActions.rejected()).sum(),"expired",sessions.values().stream().mapToLong(s->s.weaponActions.expired()).sum()));m.put("commandRuntime",Map.of("completionRequests",completionRequests,"poseRevision",poseRevision,"clones",clones.metrics(),"cloneHits",cloneHits,"cloneKills",cloneKills));m.put("fpv",Map.of("lifecycle",drones.metrics(),"denied",fpvDenied,"explosions",fpvExplosions,"capable",sessions.values().stream().filter(s->s.fpvCapable).count(),"observers",droneObservers.size(),"placed",fpvPlaced,"pendingPlacements",fpvPlacements.size(),"geometry",fpvMap.metrics(),"receipts",fpvReceipts.metrics()));m.put("grenades",Map.of("bridge",grenadeBridge.metrics(),"profiles",grenadeProfiles.size(),"unavailable",Map.copyOf(grenadeUnavailable),"active",thrownGrenades.size(),"throws",grenadeThrows,"denied",grenadeDenied,"explosions",grenadeExplosions,"hits",grenadeHits,"pollErrors",grenadePollErrors,"outbox",grenadeOutbox.metrics()));m.put("grenadeAreaPreparation",Map.of("items",grenadeAreaProfiles.size(),"profiles",grenadeAreaProfiles.values().stream().mapToInt(List::size).sum(),"gameplayIntegrated",true,"backendIntegrated",true));m.put("grenadeAreaScenes",Map.of("service",grenadeAreaScenes.metrics(),"enabledSmokeItems",enabledAreaProfiles.keySet().stream().filter(item->grenadeUseRules.get(item).handUse()&&GrenadeAreaScenes.smoke(enabledAreaProfiles.get(item))).count(),"enabledGasItems",enabledAreaProfiles.keySet().stream().filter(item->grenadeUseRules.get(item).handUse()&&GrenadeAreaScenes.gas(enabledAreaProfiles.get(item))).count(),"active",areaScenes.size(),"spawns",areaSceneSpawns,"removals",areaSceneRemovals,"enabledStatusItems",enabledAreaProfiles.keySet().stream().filter(item->grenadeUseRules.get(item).handUse()&&GrenadeAreaScenes.status(enabledAreaProfiles.get(item))).count(),"enabledContinuousItems",enabledAreaProfiles.keySet().stream().filter(item->grenadeUseRules.get(item).handUse()&&GrenadeAreaScenes.continuous(enabledAreaProfiles.get(item))).count(),"scope","continuous-healing-shields-and-durable-pulses","renderedVerified",false));m.put("grenadeAreaStore",grenadeAreas.metrics());m.put("grenadeShields",Map.of("durability",grenadeAreas.shieldMetrics(),"blocked",shieldBlocked,"errors",shieldErrors,"pending",shieldShots.size(),"items",enabledAreaProfiles.keySet().stream().filter(item->grenadeUseRules.get(item).handUse()&&GrenadeAreaScenes.shield(enabledAreaProfiles.get(item))).count()));m.put("sickness",Map.of("profiles",sicknessRules.profiles().size(),"ticks",sicknessTicks,"hits",sicknessHits,"updates",sicknessUpdates,"players",sessions.values().stream().filter(p->p.ready).map(p->Map.of("name",p.grant.name(),"states",p.sickness.json(),"exposure",p.sicknessExposure)).toList(),"nativeTickOracle",false));m.put("underbarrels",Map.of("shots",underbarrelShots,"denied",underbarrelDenied,"reloads",underbarrelReloads,"canceledReloads",underbarrelReloadCanceled,"pendingReloads",sessions.values().stream().filter(s->s.launcherReload!=null).count(),"players",sessions.values().stream().filter(s->s.ready&&s.weapon!=null&&s.weapon.launcher()!=null).map(s->Map.of("name",s.grant.name(),"factory",s.weapon.launcher().factory(),"ammo",s.weapon.launcher().ammo(),"rounds",s.weapon.launcher().rounds(),"remembered",s.weapon.launcher().remembered())).toList()));m.put("jamming",Map.of("started",unjammingStarted,"completed",unjammingCompleted,"canceled",unjammingCanceled,"denied",unjammingDenied,"pending",sessions.values().stream().filter(s->s.unjamming!=null||s.unjammingPending).count(),"players",sessions.values().stream().filter(s->s.ready&&s.weapon!=null).map(s->Map.of("name",s.grant.name(),"jammed",s.weapon.jamming().jammed(),"duration",s.weapon.jamming().duration(),"pending",s.unjamming!=null||s.unjammingPending)).toList()));m.put("primaryLaunchers",Map.of("shots",primaryLauncherShots,"denied",primaryLauncherDenied));m.put("grenadeHealing",Map.of("applied",areaHealApplied,"denied",areaHealDenied,"pending",areaHealCommits.size(),"items",enabledAreaProfiles.keySet().stream().filter(item->grenadeUseRules.get(item).handUse()&&GrenadeAreaScenes.healing(enabledAreaProfiles.get(item))).count(),"players",sessions.values().stream().filter(s->s.ready).map(s->Map.of("name",s.grant.name(),"applications",inventories.areaApplicationCount(character(s)))).toList()));m.put("grenadePulses",Map.of("applied",pulseApplied,"denied",pulseDenied,"pending",pulseCommits.size(),"items",enabledAreaProfiles.keySet().stream().filter(item->grenadeUseRules.get(item).handUse()&&GrenadeAreaScenes.pulse(enabledAreaProfiles.get(item))).count(),"players",sessions.values().stream().filter(s->s.ready).map(s->Map.of("name",s.grant.name(),"entries",s.pulses.active(System.currentTimeMillis()).stream().map(e->Map.of("id",e.id(),"source",e.source(),"item",e.item(),"until",e.until(),"stats",e.definition().stats())).toList())).toList()));m.put("grenadeRevives",Map.of("applied",revives,"denied",reviveDenied,"errors",reviveErrors,"checks",reviveChecks.size(),"pending",reviveCommits.size(),"items",enabledAreaProfiles.values().stream().filter(GrenadeAreaScenes::supportUltimate).count()));m.put("grenadeRecovery",Map.of("restored",grenadeRecovered));m.put("grenadeUse",Map.of("held",sessions.values().stream().filter(s->s.grenadeUse.held()!=null).count(),"handExplosions",grenadeHeldExplosions,"canceled",grenadeUseCanceled,"prepareDenied",grenadePrepareDenied,"cookingProfiles",grenadeUseRules.values().stream().filter(GrenadeUse.Rules::ignites).count()));m.put("playerDamageDecisions",Map.copyOf(playerDamageDecisions));m.put("combatVisibility",Map.of("blocked",blockedHits,"errors",visibilityErrors));m.put("botCombat",Map.of("hits",botHits,"deaths",botDeaths,"errors",botDamageErrors,"completionDrops",combatCompletionDrops.get(),"queued",combatCompleted.size()));m.put("worldEdit",Map.of("allowedCharacters",worldEditors.size(),"pending",sessions.values().stream().filter(s->s.editor.busy()).count()));m.put("applicationDrain",Map.of("pendingLanes",parseReady.size(),"messageBudget",64,"timeBudgetMs",2,"yields",applicationBudgetYields));m.put("running",running);m.put("backend",accounts.metrics());m.put("playerRules",Map.of("entitled",sessions.values().stream().filter(s->s.ready&&playerRules.entitled(character(s))).count(),"administratorMode",sessions.values().stream().filter(s->s.ready&&administrator(s)).count()));m.put("characterPreferences",sessions.values().stream().filter(s->s.ready).map(s->Map.of("name",s.grant.name(),"character",character(s),"faction",s.faction,"mode",s.gameplayMode.name(),"entitled",playerRules.entitled(character(s)))).toList());m.put("sceneConfiguration",Map.of("access",sceneAccess.metrics(),"denied",sceneDenied,"failed",sceneFailed,"unplaced",sceneUnplaced,"maxWriteMs",sceneMaxWriteMs,"pendingReads",sessions.values().stream().mapToInt(s->s.sceneReads.size()+s.waitingSceneReads.size()).sum(),"pendingWrites",sessions.values().stream().mapToInt(s->s.sceneSaves.size()).sum()));m.put("locations",locations.metrics());m.put("locationResidency",locations.residencyMetrics());m.put("stateSaves",locations.stateWriteMetrics());m.put("playerState",sessions.values().stream().filter(s->s.ready).map(s->Map.of("name",s.grant.name(),"yaw",s.yaw,"pitch",s.pitch,"health",s.hp,"hand",s.handContainer,"holstered",s.holstered,"damagedAt",s.damageWall)).toList());m.put("warps",warps.metrics());m.put("environment",environment.metrics());m.put("weatherConfigurations",environmentAccess.configurations.metrics());m.put("portals",Map.of("sceneStale",sessions.values().stream().mapToLong(s->s.portalLookup.sceneStale()).sum(),"sceneEpoch",world.portalEpoch(),"queries",portalQueries,"activations",portalActivations,"shut",portalsShut,"errors",portalErrors,"pending",sessions.values().stream().filter(s->s.portalLookup.busy()).count(),"coldRetries",sessions.values().stream().mapToLong(s->s.portalLookup.retries()).sum(),"stale",sessions.values().stream().mapToLong(s->s.portalLookup.stale()).sum(),"timeouts",sessions.values().stream().mapToLong(s->s.portalLookup.timeouts()).sum()));m.put("teleports",Map.of("completed",teleports,"errors",teleportErrors,"staleInputs",staleTeleportInputs,"pending",sessions.values().stream().filter(s->s.teleport!=null).count()));m.put("nativeBlocks",Map.of("access",nativeBlocks.metrics(),"denied",nativeBlockDenied,"failed",nativeBlockFailed,"intents",nativeBlockIntents,"repairs",nativeBlockRepairs,"pendingWrites",sessions.values().stream().mapToInt(s->s.blockSaves.size()).sum(),"pendingRepairs",sessions.values().stream().mapToInt(s->s.blockRepairs.size()).sum()));m.put("terrainProjection",terrainProjection.metrics());m.put("chunkManifests",Map.of("service",chunkManifests.metrics(),"sent",manifestsSent,"entries",manifestEntries,"stale",manifestStale,"failures",manifestFailures,"outstanding",sessions.values().stream().mapToInt(s->s.window.outstanding()).sum(),"known",sessions.values().stream().mapToLong(s->s.window.known()).sum(),"radius",chunkSettings.distance(),"batchSize",chunkSettings.batchSize(),"sessions",sessions.values().stream().filter(s->s.ready).map(s->Map.of("name",s.grant.name(),"radius",s.window.radius(),"loaded",s.chunks.size(),"coverageRows",s.window.coverageRows(),"outstandingLimit",s.window.limit())).toList()));m.put("chunkDelivery",Map.of("voidChunks",voidChunks,"cacheHits",chunkCacheHits,"fullResponses",chunkFullResponses,"duplicateDemands",chunkDuplicateDemands,"deferredDemands",chunkDeferredDemands,"released",chunkReleased,"receipts",sessions.values().stream().mapToInt(s->s.deliveries.size()).sum(),"pending",sessions.values().stream().mapToInt(s->s.pendingChunks.size()).sum(),"deferred",sessions.values().stream().mapToInt(s->s.window.deferred()).sum()));m.put("chunkFaults",Map.of("coordinates",sessions.values().stream().mapToLong(s->s.faults.size()).sum(),"rows",sessions.values().stream().mapToInt(s->s.faults.rows()).sum(),"queued",sessions.values().stream().mapToInt(s->s.window.faultPending()).sum()));m.put("tileRefreshes",tileRefreshes);m.put("bulkBlockRefreshes",bulkBlockRefreshes);m.put("inventory",inventories.metrics());m.put("inventoryTransfers",inventoryTransfers.metrics());m.put("vitalsCommits",Map.of("pendingMedicine",medicineCommits.size(),"pendingDeath",deathCommits.size(),"pendingAreaHeal",areaHealCommits.size(),"completed",vitalsCommits,"failures",vitalsCommitFailures));m.put("characterDeletion",characterDeletions.metrics());m.put("nativeAdmin",Map.of("accepted",nativeAdminAccepted,"denied",nativeAdminDenied,"validatedEchoes",nativeAdminEchoes,"queued",sessions.values().stream().mapToInt(s->s.nativeGrants.size()).sum(),"queuedBytes",sessions.values().stream().mapToInt(s->s.nativeGrantBytes).sum(),"pending",sessions.values().stream().filter(s->s.nativeGrantPending).count()));m.put("tick",tick);m.put("ownerSteps",ownerSteps);m.put("giveTiming",giveTiming.metrics());m.put("maxTickMs",maxTickNanos/1e6);m.put("tickTiming",Map.of("maxGapMs",maxTickGapNanos/1e6,"maxLateMs",maxTickLateNanos/1e6,"maxSocketWaitMs",maxSocketWaitNanos/1e6,"maxReceiveMs",maxReceiveNanos/1e6,"maxCompletionMs",maxCompletionNanos/1e6,"lateTicks",List.copyOf(lateTicks),"maxApplicationMs",maxApplicationNanos/1e6,"slowPackets",List.copyOf(slowPackets)));m.put("handshakeTiming",Map.of("maxCookieMs",maxHelloCookieNanos/1e6,"maxSessionMs",maxHelloSessionNanos/1e6,"maxChallengeMs",maxHelloChallengeNanos/1e6));m.put("skippedSlots",skipped);m.put("inputs",inputs);m.put("shots",shots);m.put("rustWeather",rustWeatherShown);m.put("adminMenu",adminMenu==null?Map.of():adminMenu.metrics());m.put("baseScreens",baseScreens==null?Map.of():baseScreens.metrics());m.put("reputation",reputation==null?Map.of():reputation.status());m.put("friends",friends==null?Map.of():friends.status());m.put("catalog",Map.of("given",catalogGiven,"errors",catalogErrors));m.put("seenOffset",lastSeen);m.put("creatures",nearestCreatures());m.put("serverHits",Map.of("picked",serverHits,"noTarget",serverHitMisses,"pelletShots",pelletShots,"pelletHits",pelletHits));m.put("hits",hits);m.put("deaths",deaths);m.put("corpses",corpses.metrics());m.put("entityIds",entityIds.metrics());m.put("respawnTiming",Map.of("cooldownRejected",respawnCooldowns,"retries",respawnRetries,"delaySeconds",5));m.put("respawns",respawns);m.put("lastShot",lastShot);m.put("lastReload",lastReload);m.put("lastMelee",lastMelee);m.put("applicationCounts",Map.copyOf(applicationCounts));m.put("rejected",rejected);m.put("retries",retries);m.put("reliableTransport",reliableTransportMetrics());m.put("retired",retired);m.put("connectionDiagnosticsVersion",1);m.put("disconnectReasons",Map.copyOf(disconnectReasons));m.put("recentDisconnects",List.copyOf(recentDisconnects));m.put("unknownPackets",Map.copyOf(unknown));m.put("datagrams",Map.copyOf(datagrams));m.put("connectionMismatch",connectionMismatch);m.put("transportSessions",sessions.values().stream().map(s->Map.of("accepted",s.accepted,"ready",s.ready,"rx0",s.lanes[0].rx,"rx1",s.lanes[1].rx,"held",s.lanes[0].received.size(),"retryTimeoutMs",s.retryTiming.timeout(1)/1_000_000)).toList());m.put("stamina",sessions.values().stream().filter(s->s.ready).map(s->Map.of("name",s.grant.name(),"value",s.stamina,"maximum",s.maxStamina,"reported",s.observedStamina,"mode",s.mode)).toList());m.put("equipmentStats",sessions.values().stream().filter(s->s.ready).map(s->Map.of("name",s.grant.name(),"maximumHealth",s.maxHp,"stats",s.stats,"effects",s.effects.active(System.currentTimeMillis()))).toList());m.put("players",sessions.values().stream().filter(s->s.ready).map(s->Map.of("name",s.grant.name(),"entity",s.entity,"position",s.pos.clone(),"health",s.hp,"rounds",s.rounds,"reserve",s.reserve,"capacity",s.weapon==null?0:s.weapon.capacity(),"ammo",s.weapon==null?0:s.weapon.ammo(),"unacked",s.lanes[0].sent.size()+s.lanes[1].sent.size(),"queued",s.lanes[0].queued.size()+s.lanes[1].queued.size())).toList());m.put("playerResources",sessions.values().stream().filter(s->s.ready).map(s->Map.of("entity",s.entity,"stamina",s.stamina,"maxStamina",s.maxStamina,"maxHealth",s.maxHp,"effects",s.effects.active(System.currentTimeMillis()).stream().map(CharacterEffects.Effect::id).toList())).toList());m.put("playerPostures",sessions.values().stream().filter(s->s.ready).map(s->Map.of("entity",s.entity,"locomotion",s.posture.locomotion(),"previous",s.posture.previous(),"bodyHeight",CharacterScale.height(s.posture.locomotion(),s.characterScale),"velocity",s.velocity.clone(),"speed",s.speed,"ground",s.ground)).toList());m.put("characterScale",Map.of("lastError",lastScaleError,"players",sessions.values().stream().filter(p->p.ready).map(p->Map.of("entity",p.entity,"name",p.grant.name(),"scale",p.characterScale,"capable",p.scaleCapable,"ground",p.ground,"speed",p.speed,"pending",p.scaleChange!=null||p.scaleSaving)).toList()));m.put("combatBarriers",combatBarriers.metrics());m.put("hordeCombat",hordeCombat.metrics());m.put("zombies",zombies.status());m.put("livingWorld",living.status());m.put("rustDialect",rustDialects.isEmpty()?Map.of("loaded",false):rustDialects.get(0).metrics());if(rustDialects.size()>1)m.put("rustDialectsLater",rustDialects.stream().skip(1).map(RustDialect::metrics).toList());m.put("rustDialects",rustDialects.stream().map(RustDialect::metrics).toList());m.put("livingCombat",livingCombat.metrics());m.put("economy",economy.status());if(contracts!=null)m.put("contracts",contracts.status());if(quests!=null)m.put("npcQuests",Map.of("data",quests.status(),"taken",questsTaken,"finished",questsDone));m.put("contractBoards",Map.of("enabled",boardsEnabled,"shown",boardsShown,"taken",boardsTaken,"refused",boardsRefused,"rewards",boardRewards,"error",boardError));m.put("notices",Map.of("sent",noticesSent));m.put("snowstorm",storm==null?Map.of():withLight(storm.status(System.currentTimeMillis())));if(stormEvents!=null){var events=new LinkedHashMap<String,Object>(stormEvents.status());events.put("creatures",living.eventCreatures());events.put("frostFighters",frostCrew.metrics());m.put("stormEvents",events);}m.put("newYear",newYear==null?Map.of():newYear.status());m.put("emission",emissions==null?Map.of():withWeather(emissions.status(ejection,System.currentTimeMillis())));m.put("dialogs",Map.of("enabled",dialogsEnabled,"opened",dialogOpened,"trades",dialogTrades,"last",lastDialog,"error",dialogError));m.put("traders",Map.of("useCalls",useCalls,"lastUse",lastUse,"opened",vendorOpened,"bought",vendorBought,"sold",vendorSold,"soldRoubles",vendorSoldRoubles,"failures",vendorFailures,"lastError",vendorError,"configError",traders.lastError(),"trace",List.copyOf(vendorTrace)));if(traderConfigIds<0)traderConfigIds=traders.ids().size();m.put("hazards",hazards==null?Map.of():hazards.status());m.put("loot",loot==null?Map.of("loading",lootError.isEmpty(),"error",lootError):loot.status());m.put("artefacts",artefacts==null?Map.of():artefacts.status());m.put("worldEvents",worldEvents==null?Map.of():worldEvents.status());m.put("post",post.status());m.put("market",market.status());m.put("services",Map.of("opened",Map.copyOf(servicesOpened),"care",care.status(),"upgrades",upgrades.status(),"artefacts",artefactWork.status(),"energy",energy.status(),"plates",Map.of("changed",platesChanged,"hits",plateHits,"broken",platesBroken),"artefactDischarges",artefactDischarges,"error",serviceError,"moves",List.copyOf(serviceTrace)));m.put("baseSounds",baseSounds==null?Map.of():baseSounds.status());m.put("lastPlayerHit",lastPlayerHit);m.put("playerLooks",sessions.values().stream().filter(s->s.ready).map(s->Map.of("name",s.grant.name(),"yaw",s.yaw,"pitch",s.pitch,"posture",s.posture.locomotion(),"protection",s.stats.getOrDefault("bullet_dmg_factor",0f),"plate",s.plate==null?0:s.plate.left())).toList());m.put("playerSounds",playerSounds);m.put("nightVision",Map.of("switches",nightVisionSwitches,"on",sessions.values().stream().filter(v->v.ready&&v.nightVision).map(v->v.grant.name()).toList()));m.put("footsteps",footsteps==null?Map.of():footsteps.status());m.put("dialogues",Map.of("texts",dialogues==null?Map.of():dialogues.status(),"pages",dialogPages,"voicesInKit",dialogVoices));m.put("wounds",wounds);m.put("worldLoot",worldLoot==null?Map.of():worldLoot.status());m.put("lootToast",Map.of("stack",lootStackToast,"error",lootToastError));m.put("barter",Map.of("enabled",Traders.bartersEnabled,"opened",bartersOpened,"back",bartersBack,"done",bartersDone,"failures",barterFailures,"error",barterError,"tree",Map.of("enabled",treeEnabled,"traders",traders.treeTraderCount(),"opened",treesOpened,"go",treeGo,"error",treeError)));m.put("quests",Map.of("enabled",questsEnabled,"sent",questsSent,"journals",questJournals,"tracks",questTracks,"error",questError));if(barterSample==null){try{var st=traders.stock("trader_rostok_stalker");long sleeves=st.barters().stream().filter(b->b.offers().stream().anyMatch(o->o.currency().equals("sleeves"))).count();barterSample="trader_rostok_stalker "+st.barters().size()+" / trader_sever_stalker "+traders.stock("trader_sever_stalker").barters().size();}catch(RuntimeException e){barterSample="error "+e.getMessage();}}m.put("traderConfigs",Map.of("ids",traderConfigIds,"spots",living.traders().size(),"barters",barterSample));metrics=Collections.unmodifiableMap(m);
    }
    private Map<String,Long> reliableTransportMetrics(){
        return Map.ofEntries(
            Map.entry("newDatagrams",outboundReliableDatagrams),
            Map.entry("retransmittedDatagrams",retries),
            Map.entry("queuedGame",sessions.values().stream().mapToLong(s->s.lanes[0].queued.size()).sum()),
            Map.entry("queuedTerrain",sessions.values().stream().mapToLong(s->s.lanes[1].queued.size()).sum()),
            Map.entry("udpDatagrams",reliableUdpDatagrams),
            Map.entry("udpBytes",reliableUdpBytes),
            Map.entry("chunkPayloadBytes",chunkPayloadBytes),
            Map.entry("chunkPeakInFlight",chunkPeakInFlight),
            Map.entry("chunkGapRetries",chunkGapRetries),
            Map.entry("ackOnlyDatagrams",ackOnlyDatagrams),
            Map.entry("mixedAckDatagrams",mixedAckDatagrams),
            Map.entry("acknowledgedSegments",acknowledgedSegments),
            Map.entry("shortMovementTicks",shortMovementTicks),
            Map.entry("fullMovementTicks",fullMovementTicks),
            Map.entry("chunkBackgroundDeferred",chunkBackgroundDeferred));
    }
    private void pruneBotEntities(){
        Set<BotKey> retained=new HashSet<>();
        world.snapshot().entities().forEach(bot->retained.add(botKey(bot)));
        // A viewer can miss this world snapshot while its chunk/replication lane
        // is busy. Keep the wire ID until that viewer has queued its despawn.
        for(Session viewer:sessions.values())retained.addAll(viewer.bots);
        botEntities.entrySet().removeIf(entry->{
            if(retained.contains(entry.getKey())||retainedDonor(entry.getValue()))return false;
            entityIds.release(entry.getValue());
            return true;
        });
    }
    /** Mutants are animated by the client from their behaviour state; the server picks stand, walk, run and attacks. */
    private void mobBehaviour(Session s,BotKey key,int entity,World.View bot,szserver.client.MobVisuals.Species mob,double[] position){
        long now=System.nanoTime();int swing=meleeSwing(bot);Integer last=s.mobSwing.put(key,swing);var rest=s.mobRest.computeIfAbsent(key,k->new MobRest());
        if(mob.key().equals("krovosos")){boolean hidden=cloaked(key,bot,swing);if(hidden?s.mobCloaked.add(key):s.mobCloaked.remove(key))enqueue(s,0,szserver.client.MobVisuals.cloak(tick,entity,hidden));}
        if(last!=null&&swing!=0&&swing!=last){
            var attack=mob.attacks().get(Math.floorMod(swing,mob.attacks().size()));
            enqueue(s,0,szserver.client.MobVisuals.custom(entity,attack.index(),MOB_ANIMATION_SPEED));
            enqueue(s,0,szserver.client.MobVisuals.sound(entity,mob.sounds()+".attack",position,1,1));
            s.mobBusy.put(key,now+900_000_000L);rest.playing=now+attack.nanos();s.mobState.put(key,-1);return;
        }
        if(now<s.mobBusy.getOrDefault(key,0L))return;
        double speed=Math.hypot(bot.vx(),bot.vz());int move=speed<.5?szserver.client.MobVisuals.STAND:speed<3.2?szserver.client.MobVisuals.WALK:szserver.client.MobVisuals.RUN;
        Integer previous=s.mobState.get(key);
        if(move!=szserver.client.MobVisuals.STAND){rest.since=rest.playing=0;}
        else{
            if(rest.since==0)rest.since=now;
            if(now<rest.playing||previous!=null&&previous>0&&now-rest.since<250_000_000L)return; // the animation ends first; a short stop is no rest
            if(previous!=null&&previous==move&&now>=rest.next&&!mob.idles().isEmpty()&&(living==null||!living.hunting(bot.id()))){
                var random=java.util.concurrent.ThreadLocalRandom.current();var idle=mob.idles().get(random.nextInt(mob.idles().size()));
                enqueue(s,0,szserver.client.MobVisuals.custom(entity,idle.index(),MOB_ANIMATION_SPEED));
                rest.playing=now+idle.nanos();rest.next=rest.playing+random.nextLong(4_000_000_000L,12_000_000_000L);s.mobState.put(key,-1);return;
            }
        }
        if(previous==null||previous!=move){s.mobState.put(key,move);enqueue(s,0,szserver.client.MobVisuals.locomotion(entity,move));}
    }
    /** What one player sees of a standing mutant: end of the running animation, time of the next one, standing since. */
    private static final class MobRest{long playing,next=System.nanoTime()+java.util.concurrent.ThreadLocalRandom.current().nextLong(1_000_000_000L,8_000_000_000L),since;}
    /** Bloodsuckers are invisible while they run at a player from afar, until they are close, strike, are hit or stand. */
    private static final class Cloak{boolean on;float health;int swing;long until;long tick=-1;}
    private final Map<BotKey,Cloak> cloaks=new HashMap<>();
    private boolean cloaked(BotKey key,World.View bot,int swing){
        var c=cloaks.computeIfAbsent(key,k->new Cloak());if(c.tick==tick)return c.on;c.tick=tick;long now=System.nanoTime();
        if(bot.health()<c.health||swing!=c.swing)c.until=now+2_000_000_000L;c.health=bot.health();c.swing=swing;
        if(living!=null&&living.hiding(bot.id()))return c.on=Math.hypot(bot.vx(),bot.vz())>=CloakRule.STANDING;
        double near=readySessions().stream().filter(p->p.hp>0).mapToDouble(p->Math.hypot(p.pos[0]-bot.x(),p.pos[2]-bot.z())).min().orElse(1e9);
        return c.on=now>=c.until&&CloakRule.next(c.on,Math.hypot(bot.vx(),bot.vz()),near);
    }
    private static final int MOB_ANIMATION_SPEED=31; // client speed = y / 31
    private float personHeading(World.View bot,float yaw){
        var spot=living==null?null:living.spotOf(bot.id());return spot==null||Math.hypot(bot.vx(),bot.vz())>.2?yaw:spot.direction();
    }
    private void idle(Session s,BotKey key,int entity,World.View bot,boolean fresh){
        long now=System.nanoTime();var playing=fresh?null:s.idle.get(key);if(!fresh&&(playing==null||now<playing.until()))return;
        var spot=living.spotOf(bot.id());if(spot==null)return;var clips=spot.clips();var next=IdleClips.next(clips,playing,bot.id().hashCode(),now);
        s.idle.put(key,next);enqueue(s,0,szserver.client.NpcVisuals.pose(tick,entity,clips.get(next.index())));
    }
    private static final long ACTOR_CHUNK_SETTLE=1_000_000_000L;
    /** The Rust client drops an actor that arrives before its chunk and never asks again. */
    private static boolean actorChunkReady(Session s,double x,double z){
        long key=chunkKey((int)Math.floor(x/16),(int)Math.floor(z/16));if(!s.chunks.contains(key))return false;
        Long shown=s.chunkShownAt.get(key);return shown==null||System.nanoTime()-shown>=ACTOR_CHUNK_SETTLE;
    }
    /** View distance for actors in blocks: the terrain radius, 96 to 320. */
    private static double sight(Session s){return Math.min(320,Math.max(96,s.window.radius()*16));}
    private static String clientSide(String side){return StormEvents.FROST.equals(side)?BaseScreens.NEUTRAL:side;}
    private boolean friendlyFighter(Session s,World.View bot){String side=living.fighterFaction(bot.id());return side!=null&&!fighterEnemy(side,s);}
    private void bots(Session s){
        String now=s.faction+(north(s)?":north":"");boolean turned=!now.equals(s.botSide);s.botSide=now; // people change between friend and enemy: show them again
        double sight=sight(s);World.Snapshot snapshot=world.snapshot();List<World.View> nearby=snapshot.entities().stream().filter(view->view.health()>0&&!(turned&&living.fighterFaction(view.id())!=null)&&Math.hypot(view.x()-s.pos[0],view.z()-s.pos[2])<=sight&&actorChunkReady(s,view.x(),view.z())).sorted(Comparator.comparingDouble(view->Math.hypot(view.x()-s.pos[0],view.z()-s.pos[2]))).limit(64).toList();
        botHeadings.keySet().retainAll(botEntities.keySet());cloaks.keySet().retainAll(botEntities.keySet());
        List<PlayerReplication.State> states=new ArrayList<>();Set<BotKey> visible=new HashSet<>();for(World.View bot:nearby){BotKey key=botKey(bot);livingBotPoses.put(key,bot);visible.add(key);int entity=botEntities.computeIfAbsent(key,id->entityIds.actor());double[] position={bot.x(),bot.y(),bot.z()};float yaw=BotAnimation.heading(bot,botHeadings.getOrDefault(key,0f));yaw=personHeading(bot,yaw);botHeadings.put(key,yaw);
            var mob=szserver.client.MobVisuals.species(bot.id());boolean fresh=!s.bots.contains(key);
            if(mob!=null&&s.bots.add(key)){if(!s.mobConfigsSent){enqueue(s,0,szserver.client.MobVisuals.configs());s.mobConfigsSent=true;}enqueue(s,0,szserver.client.MobVisuals.spawn(entity,position,yaw,0,mob,szserver.client.MobVisuals.look(bot.id())));s.mobState.remove(key);s.mobRest.remove(key);s.mobSwing.remove(key);s.mobCloaked.remove(key);}
            else if(mob==null&&s.bots.add(key)){boolean zombie=ZombieHorde.owns(bot.id());String livingName=living.name(bot.id());enqueue(s,0,szserver.client.NpcVisuals.spawn(entity,zombie?"Зомби":livingName!=null?livingName:bot.kind()+"-"+bot.id().substring(0,Math.min(8,bot.id().length())),position,yaw,0,bot,tick,living.traderOf(bot.id())!=null?Services.role(living.traderOf(bot.id())):null,living.traderOf(bot.id())!=null||"stalker".equals(living.kind(bot.id()))?BaseScreens.factionTitle(npcFaction(bot)):friendlyFighter(s,bot)?BaseScreens.factionTitle(clientSide(living.fighterFaction(bot.id()))):null,friendlyFighter(s,bot)?clientSide(living.fighterFaction(bot.id())):npcFaction(bot),face(bot)));if(living.traderOf(bot.id())!=null){enqueue(s,0,Traders.friendly(entity));try{if(hasWords(bot))enqueue(s,0,Traders.talkable(UUID.fromString(bot.id())));}catch(IllegalArgumentException ignored){}}}
            if(mob==null)idle(s,key,entity,bot,fresh);
            var appearance=bot.presentation();if(!Objects.equals(s.botAppearances.get(key),appearance)){
                if(!appearance.attributes().isEmpty())enqueue(s,0,szserver.client.NpcVisuals.attributes(tick,entity,appearance.wire(),bot));
                s.botAppearances.put(key,appearance);
            }
            Float previous=s.botHealth.put(key,bot.health()),maximum=s.botMaximum.put(key,bot.maximumHealth());if(previous==null||previous!=bot.health()||maximum==null||maximum!=bot.maximumHealth())enqueue(s,0,szserver.client.NpcVisuals.vitals(tick,entity,bot.health(),bot.maximumHealth(),bot.aiming(),bot));
            if(mob!=null){mobBehaviour(s,key,entity,bot,mob,position);states.add(new PlayerReplication.State(entity,position,yaw,0,new byte[0]));}
            else {var pose=BotAnimation.state(bot,yaw).swing(meleeSwing(bot));var reload=fighters.reload(bot.id());if(reload==null)reload=frostCrew.reload(bot.id());if(reload!=null)pose=reload.now()?pose.reload(reload.count(),reload.seconds()):pose.loaded(reload.count());states.add(new PlayerReplication.State(entity,position,yaw,fighters.pitch(bot.id())+frostCrew.pitch(bot.id()),PlayerAnimationPackets.component(pose)));}
        }
        for(World.View dead:snapshot.entities())if(dead.health()<=0){BotKey key=botKey(dead);if(s.bots.contains(key)&&bodyPending(key))visible.add(key);}
        for(BotKey id:new ArrayList<>(s.bots))if(!visible.contains(id)){s.bots.remove(id);s.idle.remove(id);s.mobState.remove(id);s.mobRest.remove(id);s.mobSwing.remove(id);s.mobBusy.remove(id);s.mobCloaked.remove(id);s.botHealth.remove(id);s.botMaximum.remove(id);s.botAppearances.remove(id);Integer entity=botEntities.get(id);if(entity!=null){s.botReplication.forget(entity);if(!retainedDonor(entity))enqueue(s,0,Wire.frame(2028,Wire.bytes(o->o.writeInt(entity))));}}
        Lane output=s.lanes[0];
        if(output.queued.size()>32||output.sent.size()>=WINDOW){replicationDeferred++;return;}
        var delivery=s.botReplication.prepare(tick,s.entity,states);
        if(delivery!=null){int fragments=(delivery.frame().length+FRAGMENT-1)/FRAGMENT;
            if(output.queued.size()+fragments<=MAX_QUEUE){enqueue(s,0,delivery.frame());delivery.accepted().run();replicationFrames++;replicationRecords+=delivery.records();replicationBytes+=delivery.frame().length;}
            else replicationDeferred++;
        }
    }
    private CharacterLocations.PlayerState playerState(Session s){return new CharacterLocations.PlayerState(s.yaw,s.pitch,s.hp,s.handContainer,s.holstered,s.damageWall,s.stamina,s.sickness,s.knock.liftedAt());}
    private void observePlayer(Session s){var state=playerState(s);if(s.teleport!=null&&locations.position(character(s))!=null)locations.observeState(character(s),state);else locations.observe(character(s),point(s.pos),state);}
    private void sessionError(Session s,String reason,Throwable failure){if(sessions.get(s.address)!=s)return;System.err.println("[native-session] "+reason+" ready="+s.ready+" peer="+s.address);failure.printStackTrace(System.err);remove(s,reason);}
    private void remove(Session s){remove(s,"session_closed");}
    private void remove(Session s,String reason){
        if(sessions.get(s.address)!=s||s.disconnecting)return;
        s.disconnecting=true;
        if(s.ready&&s.knock.down()&&!closed)bleedOut(s);
        if(s.grant!=null&&s.ready&&sessions.get(s.address)==s)releaseAnomalies(s);inventoryTransfers.discard(s);itemDrops.discard(s);environmentAccess.disconnect(s.environmentClient);if(!sessions.remove(s.address,s))return;if(loot!=null)loot.left(s);if(signals!=null&&s.ready)signals.left(s);if(s.ready){squads.leave(squadPlayer(s));friendsLeft(s);if(speak!=null&&sessions.values().stream().noneMatch(o->o.ready&&character(o).equals(character(s))))speak.leave(character(s),null);}disconnectReasons.merge(reason,1L,Long::sum);Map<String,Object> event=Map.of("reason",reason,"tick",tick,"ready",s.ready,"peer",s.address.toString(),"character",s.grant==null?"":s.grant.characterId().toString(),"clientId",s.clientId,"lastReceiveMs",Math.max(0,(System.nanoTime()-s.last)/1_000_000),"queued",s.lanes[0].queued.size()+s.lanes[1].queued.size(),"unacked",s.lanes[0].sent.size()+s.lanes[1].sent.size());if(recentDisconnects.size()==8)recentDisconnects.removeFirst();recentDisconnects.addLast(event);System.err.println("[native-session] disconnected "+event);screenshots.disconnected(s.incarnation);if(s.grant!=null)characterSessions.retire(character(s),s);for(AreaScene area:areaScenes.values())area.recipients.remove(new Recipient(s.address,s.incarnation));s.grenadeUse.cancel();parseReady.removeIf(target->target.session()==s);for(Lane lane:s.lanes)lane.parsing=false;clones.forget(s);s.poses.clear();detachVehicleContact(s);vehicleContacts.forget(s);clearVehicleAction(s);for(var car:vehicles.forget(s))emitVehicle(car,VehicleWire.DESPAWN);recallFpv(s);for(Set<Session> observers:droneObservers.values())observers.remove(s);s.fpvWorldSent.clear();entityIds.release(s.entity);if(s.ready&&!s.respawning&&locations.healthy())try{observePlayer(s);savePlayerState(s);}catch(IllegalArgumentException ignored){}locations.flush();if(s.locationLease!=null){s.locationLease.close();s.locationLease=null;}if(s.inventoryPinned){inventories.deactivate(character(s));s.inventoryPinned=false;}retired++;for(Session other:new ArrayList<>(sessions.values()))if(other.ready&&s.ready){other.poses.remove(s.entity);other.replication.forget(s.entity);if(other.scaleCapable)enqueueOrRetire(other,CharacterScale.remove(s.entity,++scaleRevision));enqueueOrRetire(other,Wire.frame(2028,Wire.bytes(o->o.writeInt(s.entity))));}}
    @Override public void close()throws Exception{
        NpcEditorHooks.close(this);
        synchronized(this){if(closed)return;closed=true;}commands.unbindPlayerInventories(adminInventories);
        Exception failure=null;try{adminInventories.close();}catch(Exception error){failure=error;}
        running=false;for(AutoCloseable socket:List.of(gateway,udp))try{socket.close();}catch(Exception error){if(failure==null)failure=error;else failure.addSuppressed(error);}
        try{transport.join(2000);acceptor.join(2000);}catch(InterruptedException error){Thread.currentThread().interrupt();if(failure==null)failure=error;else failure.addSuppressed(error);}
        if(speak!=null)speak.close();
        if(transport.isAlive()||acceptor.isAlive()){IllegalStateException timeout=new IllegalStateException("game_shutdown_timeout");if(failure!=null)timeout.addSuppressed(failure);throw timeout;}
        for(Session session:sessions.values()){inventoryTransfers.discard(session);itemDrops.discard(session);}
        screenshots.close();
        try{if(statTuning!=null)statTuning.close();}catch(Exception error){if(failure==null)failure=error;else failure.addSuppressed(error);}
        try{Workers.stop(logins);}catch(Exception error){if(failure==null)failure=error;else failure.addSuppressed(error);}
        try{
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
            while(grenadeBridge.pending()!=0){inventories.drain();grenadeBridge.drain();if(System.nanoTime()>deadline)throw new IllegalStateException("grenade_shutdown_admission_timeout");Thread.sleep(2);}
            if(grenadeSave!=null)grenadeSave.get(10,TimeUnit.SECONDS);
            var finalState=world.submit(w->w.grenades().freeze()).get(10,TimeUnit.SECONDS);
            grenadeOutbox.save(finalState,List.of()).get(10,TimeUnit.SECONDS);
        }catch(Exception error){if(failure==null)failure=error;else failure.addSuppressed(error);}
        try{long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);while(!shieldShots.isEmpty()||combatBarriers.pending()!=0){advanceShieldShots();combatBarriers.advance();if(System.nanoTime()>deadline)throw new IllegalStateException("shield_shutdown_timeout");Thread.sleep(2);}}catch(Exception error){if(failure==null)failure=error;else failure.addSuppressed(error);}
        for(var check:reviveChecks.values())check.placement().cancel(false);reviveChecks.clear();
        // Accepted inventory callbacks may still change vitals. Keep locations/codecs open until they finish.
        for(AutoCloseable resource:List.of(characterDeletions,accounts,inventories))try{resource.close();}catch(Exception error){if(failure==null)failure=error;else failure.addSuppressed(error);}
        // Game-owner callbacks may still update these right up to the inventory seal.
        for (Runnable flush : List.<Runnable>of(reputation::close, friends::close, quests::close,
                ()->{if(loot!=null)loot.save();}, ()->{if(newYear!=null)newYear.save();}, treeHost::close, ()->{if(newYearTree!=null)newYearTree.close();}, ()->{if(artefacts!=null)artefacts.close();}, ()->{if(skyLight!=null)skyLight.close();})) {
            try { flush.run(); }
            catch(Exception error){if(failure==null)failure=error;else failure.addSuppressed(error);}
        }
        try{long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);while(!medicineCommits.isEmpty()||!deathCommits.isEmpty()||!areaHealCommits.isEmpty()||!pulseCommits.isEmpty()||!reviveCommits.isEmpty()){advanceVitals();if(System.nanoTime()>deadline)throw new IllegalStateException("vitals_shutdown_timeout");Thread.sleep(2);}}catch(Exception error){if(failure==null)failure=error;else failure.addSuppressed(error);}
        for(Session s:sessions.values())if(s.ready&&!s.respawning&&locations.healthy())try{observePlayer(s);savePlayerState(s);}catch(Exception error){if(failure==null)failure=error;else failure.addSuppressed(error);}
        for(AutoCloseable resource:List.of(locations,locationName,warps,allianceState,sceneAccess,environmentAccess,nativeBlocks,chunkManifests,terrainProjection,nativePackets,worldItems,fpvMap,fpvReceipts,grenadeOutbox,grenadeAreas,grenadeAreaScenes))try{resource.close();}catch(Exception error){if(failure==null)failure=error;else failure.addSuppressed(error);}
        if(failure!=null)throw failure;
    }
}
