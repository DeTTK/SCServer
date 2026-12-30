package szserver.net;

import java.io.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Translates frames between the kit and the Rust client: by-name envelopes (id 5) and numeric ids are renamed,
 * bodies that differ go through the converters. Table: szserver/net/rust-dialect.txt (kit id, kit class, name, Rust id).
 * One table per client build; the login names the build by its protocol UUID.
 */
final class RustDialect {
    /** reply != null: a finished Rust frame to send back; the packet needs no handler. */
    record In(int id,byte[] body,byte[] reply){In(int id,byte[] body){this(id,body,null);}}
    /** Packet recorder of one connection: count, bytes and last time per packet name. */
    static final class Recorder{
        volatile boolean on;private final Map<String,long[]> sent=new HashMap<>(),received=new HashMap<>();
        synchronized void add(boolean toClient,String name,int size){long[] row=(toClient?sent:received).computeIfAbsent(name,k->new long[3]);row[0]++;row[1]+=size;row[2]=System.currentTimeMillis();}
        synchronized void clear(){sent.clear();received.clear();}
        synchronized Map<String,Object> view(){return Map.of("on",on,"received",rows(sent),"sent",rows(received));} // as seen from the client
        private static List<Map<String,Object>> rows(Map<String,long[]> m){var out=new ArrayList<Map<String,Object>>();m.forEach((n,r)->out.add(Map.of("name",n,"count",r[0],"bytes",r[1],"last",r[2])));return out;}
    }
    /** Per-connection values that only the Rust layouts carry. */
    static final class Peer{
        final Recorder recorder=new Recorder();
        /** Weapon UUID of the last reload request; the reload start must return it. */
        volatile UUID reloadItem;
        /** Day number for the clock frames while a weather needs one (RustWeather.start), -1 = natural day. */
        volatile long weatherDay=-1;
        /** Number of the last storage page request, returned in the reply. -1 = none. */
        volatile int storageRequest=-1;
        /** Scanner chosen in the tool wheel, in front of every scanner packet; number and type of the last scan or search request. */
        volatile UUID scanner;volatile int scanRequest=-1,scanAnswer;
        /** Shot sequence -> first entity the client reported as hit. */
        final Map<Integer,RustIncoming.ShotTarget> shotTargets=Collections.synchronizedMap(new LinkedHashMap<>(){@Override protected boolean removeEldestEntry(Map.Entry<Integer,RustIncoming.ShotTarget> e){return size()>64;}});
    }
    private final UUID protocol;
    /** The converters write the numbers of the first build; these map them to a later one (rows "rpc" of its table). */
    private final Map<String,Map<Integer,Integer>> later=new HashMap<>(),first=new HashMap<>();
    private RustDialect base;private RustEntities.Build entities=RustEntities.FIRST;
    private final Map<String,String> realByKitClass=new HashMap<>();
    private final Map<Integer,String> realByKitId=new HashMap<>(),realByRustId=new HashMap<>();
    private final Map<String,Integer> kitByReal=new HashMap<>(),rustByReal=new HashMap<>();
    /** Packets that are not sent to the Rust client. */
    private final Set<String> withheld=Set.of();
    private final Map<String,AtomicLong> sent=new ConcurrentHashMap<>(),dropped=new ConcurrentHashMap<>(),received=new ConcurrentHashMap<>(),ignored=new ConcurrentHashMap<>();
    private final AtomicLong sessions=new AtomicLong();
    /** -Dszserver.rustDump=<folder> writes the first bodies of every packet type (kit layout). */
    private final java.nio.file.Path dump=System.getProperty("szserver.rustDump")==null?null:java.nio.file.Path.of(System.getProperty("szserver.rustDump"));
    private final Map<String,AtomicLong> dumped=new ConcurrentHashMap<>();
    private void sample(String direction,String real,byte[] stream,int from,int to){
        if(dump==null)return;String name=simple(real);long n=dumped.computeIfAbsent(direction+name,k->new AtomicLong()).incrementAndGet();if(n>4)return;
        try{java.nio.file.Files.createDirectories(dump);java.nio.file.Files.write(dump.resolve(name+"."+direction+"."+n+".bin"),Arrays.copyOfRange(stream,from,to));}catch(IOException ignored){}
    }

    static{
        RustOutgoing.decompress=frame->{long size=com.github.luben.zstd.Zstd.decompressedSize(frame);if(size<0||size>(64<<20))throw new IllegalArgumentException("inventory_expansion_limit");return com.github.luben.zstd.Zstd.decompress(frame,(int)size);};
        RustOutgoing.sceneObject=frame->RustChunks.sceneObject(frame,hash->null);
    }
    private RustDialect(UUID protocol){
        this.protocol=protocol;
        if(dump!=null)RustEntities.failures=(why,kit)->{
            String name="EntityFailure."+why.replaceAll("[^A-Za-z0-9_.-]","_");long n=dumped.computeIfAbsent(name,k->new AtomicLong()).incrementAndGet();if(n>8)return;
            try{java.nio.file.Files.createDirectories(dump);java.nio.file.Files.write(dump.resolve(name+"."+n+".bin"),kit);}catch(IOException ignored){}
        };
    }
    /** Empty when no table is packaged. */
    static List<RustDialect> loadAll(){
        var all=new ArrayList<RustDialect>();for(String table:List.of("rust-dialect.txt","rust-dialect-1ae411a6.txt")){RustDialect d=load(table);if(d==null)continue;if(!all.isEmpty()){d.base=all.get(0);d.entities=RustEntities.SECOND;}all.add(d);}return List.copyOf(all);
    }
    private static RustDialect load(String table){
        try(InputStream in=RustDialect.class.getResourceAsStream(table)){
            if(in==null)return null;
            RustDialect d=null;
            for(String line:new String(in.readAllBytes(),StandardCharsets.UTF_8).split("\n")){
                if(line.startsWith("# protocol=")){d=new RustDialect(UUID.fromString(line.substring(11,47)));continue;}
                if(line.isBlank()||line.startsWith("#"))continue;
                if(d==null)throw new IOException("rust_dialect_header");
                String[] p=line.split("\t");if(p.length<4)throw new IOException("rust_dialect_row");
                if(p[0].equals("rpc")){int own=Integer.parseInt(p[2]),old=Integer.parseInt(p[3]);d.later.computeIfAbsent(p[1],k->new HashMap<>()).put(old,own);d.first.computeIfAbsent(p[1],k->new HashMap<>()).put(own,old);continue;}
                int kit=Integer.parseInt(p[0]),rust=Integer.parseInt(p[3].trim());String real=p[2];
                if(!p[1].isEmpty())d.realByKitClass.put(p[1],real);
                d.realByKitId.put(kit,real);d.realByRustId.put(rust,real);d.kitByReal.put(real,kit);d.rustByReal.put(real,rust);
            }
            return d;
        }catch(IOException|RuntimeException error){System.err.println("Rust dialect table unreadable: "+error);return null;}
    }
    private int number(boolean toFirst,String table,int type){var map=(toFirst?first:later).get(table);return map==null?type:map.getOrDefault(type,65535);}
    /** Request and response bodies: {i32 number; u16 type; ...}. */
    private byte[] retype(boolean toFirst,String table,byte[] body){
        if(base==null||body==null||body.length<6)return body;byte[] out=body.clone();ByteBuffer b=ByteBuffer.wrap(out);b.putShort(4,(short)number(toFirst,table,b.getShort(4)&65535));return out;
    }
    /** Packet in the numbers of the first build -> frame for this client; empty when it has no such packet. */
    byte[] pinned(int id,byte[] body){
        if(base==null)return Wire.frame(id,body);String real=base.realByRustId.get(id);Integer own=real==null?null:rustByReal.get(real);
        if(own!=null&&simple(real).equals("PacketFCOccurrenceData"))body=RustRpc.occurrenceTypes(body,t->number(false,"RSP_CB",t));
        if(own==null||body==null){count(dropped,"pinned:"+(real==null?id:simple(real)));return new byte[0];}
        count(sent,simple(real));return Wire.frame(own,body);
    }
    /** Backend wrapper {varint packet id; body; bool}: the inner id in the numbers of the first build. */
    private byte[] rewrap(byte[] wrapper)throws IOException{
        if(base==null)return wrapper;ByteBuffer b=ByteBuffer.wrap(wrapper);int id=Wire.varint(b);if(id==5)return wrapper;
        String real=realByRustId.get(id);Integer old=real==null?null:base.rustByReal.get(real);if(old==null){trace("wrapped ? "+id,wrapper);old=99;}
        var out=new ByteArrayOutputStream();for(int v=old;;v>>>=7){if(v<128){out.write(v);break;}out.write(v&127|128);}
        out.write(wrapper,b.position(),b.remaining());return out.toByteArray();
    }
    boolean matches(UUID candidate){boolean same=protocol.equals(candidate);if(same)sessions.incrementAndGet();return same;}
    private static void count(Map<String,AtomicLong> map,String key){if(map.size()<512||map.containsKey(key))map.computeIfAbsent(key,k->new AtomicLong()).incrementAndGet();}
    private static String simple(String real){return real.substring(real.lastIndexOf('.')+1);}

    /** Server to client: renames every frame of a stream; unknown and withheld packets are dropped. */
    byte[] outgoing(byte[] stream,Peer peer){
        try{
            ByteBuffer b=ByteBuffer.wrap(stream);ByteArrayOutputStream result=new ByteArrayOutputStream(stream.length+64);
            while(b.hasRemaining()){
                int start=b.position(),descriptor=Wire.varint(b),size=descriptor>>>1,body=b.position();
                if(size<1||size>b.remaining())throw new IOException("rust_outbound_frame_size");
                int end=body+size;
                if((descriptor&1)!=0){result.write(stream,start,end-start);b.position(end);continue;}
                int oldLimit=b.limit();b.limit(end);int id=Wire.varint(b);b.limit(oldLimit);int at=b.position();
                String real;int payload=at;
                if(id==5||id==1501){
                    if(end-at<2)throw new IOException("rust_outbound_name");
                    int length=((stream[at]&255)<<8)|(stream[at+1]&255);if(at+2+length>end)throw new IOException("rust_outbound_name");
                    String name=new String(stream,at+2,length,StandardCharsets.UTF_8);payload=at+2+length;
                    real=name.startsWith("exbo.")?name:realByKitClass.get(name);
                    if(real==null){count(dropped,"unknown:"+name);b.position(end);continue;}
                }else if(id<100||id>=10000){result.write(stream,start,end-start);b.position(end);continue;}
                else{real=realByKitId.get(id);if(real==null){count(dropped,"unknown id:"+id);b.position(end);continue;}}
                sample("s2c",real,stream,payload,end);if(peer!=null&&peer.recorder.on)peer.recorder.add(true,simple(real),end-payload);
                Integer rust=rustByReal.get(real);
                if(rust==null||withheld.contains(simple(real))){count(dropped,simple(real));b.position(end);continue;}
                // The Rust client has one clock for timers and dates (PacketTimeData, epoch + elapsed * speed) and a day counter for sky
                // and HUD (PacketFC4UpdateTime {i64 age; i64 day ticks}, 160000 ticks = 8000 s, tick 0 = 07:00, negative = stopped).
                // The kit gets two PacketTimeData frames: {wall clock, marker -0.25} and {midnight + time of day, 10.8 * day speed}.
                // The first becomes the clock at speed 1, the second the day counter.
                if(simple(real).equals("PacketTimeData")&&end-payload>=12){
                    ByteBuffer frame=ByteBuffer.wrap(stream,payload,end-payload);long epoch=frame.getLong();float speed=frame.getFloat();
                    if(speed==-.25f){byte[] wall=Arrays.copyOfRange(stream,payload,end);ByteBuffer.wrap(wall).putFloat(8,1f);result.write(Wire.frame(rust,wall));count(sent,"PacketTimeData");}
                    else{
                        Integer day=rustByReal.get("exbo.stalcraft.engine.world.packets.PacketFC4UpdateTime");
                        if(day!=null){
                            // Weather schedules are seeded by the day number, so it has to grow.
                            double hours=Math.floorMod(epoch,86_400_000L)/3_600_000d;long number=peer!=null&&peer.weatherDay>0?peer.weatherDay:RustWeather.naturalDay(solarDay);
                            result.write(Wire.frame(day,RustWeather.updateTime(System.currentTimeMillis(),hours,number,speed==0)));count(sent,"PacketFC4UpdateTime (from the solar frame)");
                        }
                    }
                    b.position(end);continue;
                }
                byte[] adapted;
                try{adapted=adapt(simple(real),Arrays.copyOfRange(stream,payload,end),peer);}catch(RuntimeException unconvertible){adapted=null;}
                if(adapted==null){count(dropped,"adapter:"+simple(real));b.position(end);continue;}
                result.write(Wire.frame(rust,adapted));count(sent,simple(real));
                // A map page from the server is used only when its id equals the location variant id. One page covering the whole
                // world after every location packet keeps the minimap working outside the client's own pages.
                if(simple(real).equals("PacketFCLocationInfo")){
                    Integer pages=rustByReal.get("exbo.stalcraft.game.map.packets.PacketFCLocationsMapPagesInfo");String variant=locationVariant(stream,payload,end)==null?null:LOCATION;
                    if(pages!=null&&variant!=null){result.write(Wire.frame(pages,RustMapPages.world(variant)));count(sent,"PacketFCLocationsMapPagesInfo (added)");}
                }
                b.position(end);
            }
            return result.toByteArray();
        }catch(IOException|BufferUnderflowException|IndexOutOfBoundsException error){throw new IllegalArgumentException("rust_outbound_framing",error);}
    }
    /** Game days on the server clock and end of the last emission in wall ms; set by GameServer. */
    static volatile long solarDay,lastEmissionEnd;
    /** Location id sent to the Rust client. A shelter counts only when its id contains the location id, and nearly all contain "_".
     * The map page uses the same id. */
    static final String LOCATION="_";
    private static byte[] location(byte[] body){
        if(locationVariant(body,0,body.length)==null)return body;int old=((body[1]&255)<<8)|(body[2]&255);byte[] id=LOCATION.getBytes(StandardCharsets.UTF_8);
        return ByteBuffer.allocate(body.length-old+id.length).put(body[0]).putShort((short)id.length).put(id).put(body,3+old,body.length-3-old).array();
    }
    /** Location info starts with {u8 1; UTF variant id}. */
    private static String locationVariant(byte[] stream,int from,int to){
        if(to-from<3||stream[from]!=1)return null;int length=((stream[from+1]&255)<<8)|(stream[from+2]&255);
        return length==0||from+3+length>to?null:new String(stream,from+3,length,StandardCharsets.UTF_8);
    }
    /** Bodies that differ between the clients; others pass unchanged. */
    private byte[] adapt(String name,byte[] body,Peer peer){
        // The Rust tail is flag, flag, added flag, list gate, final flag. Valid while the gate is 0.
        if(name.equals("PacketFCLocationInfo"))body=location(body);
        if(name.equals("PacketFCSpecialLocalizedLocationNames")&&body.length>4)return Wire.concat(Arrays.copyOf(body,4),location(Arrays.copyOfRange(body,4,body.length))); // one entry, same id as above
        if(name.equals("PacketFCLocationInfo")&&body.length>=2&&body[body.length-2]==0){
            byte[] out=new byte[body.length+1];System.arraycopy(body,0,out,0,body.length-2);out[body.length-1]=body[body.length-2];out[body.length]=body[body.length-1];return out;
        }
        if(name.equals("PacketUserProfile")&&base!=null)return RustOutgoing.laterUserProfile(body);
        if(name.equals("PacketXFCMapChunks"))return RustChunks.mapChunks(body);
        if(name.equals("PacketXFCChunksHandshake"))return RustChunks.handshake(body);
        // A converter returns null for a body it cannot convert; the frame is dropped and counted.
        if(name.equals("PacketFCSpawnEntityPlayer"))return RustEntities.spawnPlayer(body,entities);
        if(name.equals("PacketFCSpawnGenericEntity"))return RustEntities.spawnGeneric(body,entities);
        if(name.equals("PacketFCEntityUpdateBatch"))return RustEntities.entityUpdateBatch(body,entities);
        if(name.equals("PacketFCSyncMovementState"))return RustEntities.syncMovementState(body);
        if(name.equals("PacketFCMovementUpdate"))return RustEntities.movementUpdate(body);
        // Request, response and occurrence type numbers differ.
        if(name.equals("PacketFCResponse"))return retype(false,"RSP_CF",RustRpc.response(false,body,base!=null));
        if(name.equals("PacketBCResponse"))return retype(false,"RSP_CB",RustRpc.response(true,body,base!=null));
        if(name.equals("PacketFCOccurrenceData")){byte[] renumbered=RustRpc.occurrenceData(body);if(renumbered==null)return null;renumbered=RustWeather.repairEmission(renumbered,lastEmissionEnd);return base==null?renumbered:RustRpc.occurrenceTypes(renumbered,t->number(false,"RSP_CB",t));}
        // For the receiver (entity 0) the reload start needs the weapon UUID, the storage reply the request number.
        if(name.equals("PacketFCReloadStart"))return RustOutgoing.reloadStart(body,peer!=null&&body.length>=4&&ByteBuffer.wrap(body).getInt()==0?peer.reloadItem:null);
        if(name.equals("PacketFCOpenPersonalStorage"))return RustOutgoing.openPersonalStorage(body,peer==null?0:Math.max(0,peer.storageRequest));
        body=CrucialRust.convert(name,body,peer==null?null:peer.scanner,base!=null);if(body==null)return null;if(base!=null&&name.equals("PacketFCWorldEventStatus"))body=CrucialRust.statusType(body,t->number(false,"RSP_CB",t)); // world events, scanner
        return RustOutgoing.convert(name,body);
    }
    /** Client to server: the kit id, or null when the packet has no kit counterpart. */
    In incoming(int id,byte[] body,Peer peer)throws IOException{
        String real;
        if(id==5){var in=Wire.input(body);real=in.readUTF();body=in.readAllBytes();}
        else if(id<100||id>=10000)return new In(id,body);
        else{real=realByRustId.get(id);if(real==null){count(ignored,"unknown id:"+id);trace("? "+id,body);return null;}}
        sample("c2s",real,body,0,body.length);if(peer!=null&&peer.recorder.on)peer.recorder.add(false,simple(real),body.length);
        Integer kit=kitByReal.get(real);
        if(kit==null){count(ignored,simple(real));return null;}
        // The Rust chunk request carries 64-bit cache revisions; null = answer every chunk in full.
        if(simple(real).equals("PacketXCFChunksHandshake")){try{body=RustChunks.chunkRequest(body,null);}catch(RuntimeException malformed){count(ignored,"adapter:PacketXCFChunksHandshake");return null;}}
        // Read the values that only the Rust layout has, then rewrite the body to the kit layout.
        if(peer!=null){
            String name=simple(real);
            if(name.equals("PacketCFReloadRequest")){UUID item=RustIncoming.reloadItem(body);if(item!=null)peer.reloadItem=item;}
            else if(name.equals("PacketCFOpenPersonalStorageRequest"))peer.storageRequest=RustIncoming.storageRequest(body);
            else if(name.equals("PacketCFShootRequest")&&body.length>=84){var target=RustIncoming.shotTarget(body);if(target!=null)peer.shotTargets.put(ByteBuffer.wrap(body).getInt(body.length-5),target);}
        }
        if(!simple(real).equals("PacketCFRequest")&&!simple(real).equals("PacketClient2BackendProxyWrapper")&&!simple(real).equals("PacketXCFChunksHandshake")){
            body=RustIncoming.convert(simple(real),body);
            if(body==null){count(ignored,"adapter:"+simple(real));return null;}
        }
        // Requests without a handler get an empty reply, the others are renumbered.
        if(simple(real).equals("PacketCFRequest")||simple(real).equals("PacketClient2BackendProxyWrapper")){
            boolean backend=!simple(real).equals("PacketCFRequest");
            if(!backend&&body.length>=22){ // start of a signal scan {UUID; i32}; the later build also asks for a search this way {UUID; UUID}
                int type=ByteBuffer.wrap(body).getShort(4)&65535;boolean start=type==(base==null?96:84),search=base!=null&&type==51;
                if(start||search){if(peer!=null){peer.scanRequest=ByteBuffer.wrap(body).getInt();peer.scanAnswer=search?90:base==null?32:12;}trace(start?"scan start":"signal search",body);return new In(start?576:2032,Arrays.copyOfRange(body,6,body.length));}
            }
            if(backend)body=rewrap(body);
            if(backend)try{ // packets inside the envelope: read mark, send letter, place lot
                var inner=MailPackets.unwrap(body);Integer wrapped=inner.name()!=null?kitByReal.get(inner.name()):MailPackets.RUST_WRAPPED.get(inner.id());
                if(wrapped!=null&&MailPackets.RUST_WRAPPED.containsValue(wrapped)){trace("wrapped "+wrapped,inner.body());count(received,"wrapped "+wrapped);return new In(wrapped,inner.body());}
            }catch(java.io.IOException|RuntimeException other){}
            if(backend){body=RustRpc.backendBody(body);if(body==null){count(ignored,"rpc:backend packet without request");return null;}}
            body=retype(true,backend?"REQ_CB":"REQ_CF",body);if(backend&&body.length>=11&&body[4]==0&&body[5]==61){trace("voice join",body);count(received,"voice join");return new In(RustVoice.JOIN_REQUEST,body);}
            byte[] empty=retype(false,backend?"RSP_CB":"RSP_CF",RustRpc.emptyReply(backend,body));
            Integer answer=rustByReal.get("exbo.stalcraft.engine.network.packet.defaults."+(backend?"PacketBCResponse":"PacketFCResponse"));
            if(empty!=null&&answer!=null){count(received,simple(real)+" (answered empty)");return new In(-1,null,Wire.frame(answer,empty));}
            body=RustRpc.request(backend,body);if(body==null){count(ignored,"rpc:"+(backend?"backend":"game")+" request without handler");return null;}
            if(backend)kit=kitByReal.get("exbo.stalcraft.engine.network.packet.defaults.PacketCFBRequest");
            if(kit==null)return null;
        }
        trace(simple(real),body);
        count(received,simple(real));return new In(kit,body);
    }
    /** Answer to a voice join in the layout and numbers of this client. */
    byte[] voiceReply(byte[] body){return Wire.frame(rustByReal.get("exbo.stalcraft.engine.network.packet.defaults.PacketBCResponse"),retype(false,"RSP_CB",body));}
    /** Reply to the last scan or search request; null when there is none. Without it the client sends no further request. */
    byte[] scanAnswer(Peer peer,UUID scanner,int result){
        Integer id=rustByReal.get("exbo.stalcraft.engine.network.packet.defaults.PacketFCResponse");int number=peer.scanRequest;if(id==null||number<0)return null;peer.scanRequest=-1;
        return Wire.frame(id,Wire.bytes(o->{o.writeInt(number);o.writeShort(peer.scanAnswer);
            if(peer.scanAnswer==90){o.writeBoolean(result==SignalPackets.SUCCESS);o.writeByte(1);return;} // search: done, no message on the scanner
            o.writeByte(scanner==null?1:0);if(scanner!=null){o.writeLong(scanner.getMostSignificantBits());o.writeLong(scanner.getLeastSignificantBits());}o.writeInt(result);}));
    }
    /** Last non-routine client packets, newest last (health game.rustDialect.recent). */
    private final ArrayDeque<String> recent=new ArrayDeque<>();
    private static final Set<String> ROUTINE=Set.of("PacketCFMovementUpdate","PacketCFNanoTimeRequest","PacketPredictionAck","PacketXCFChunksHandshake","PacketAskGOTeleportAvailability","PacketCFCheckNpcsAvailability","PacketCFMovementSyncAck");
    private void trace(String name,byte[] body){
        if(ROUTINE.contains(name))return;StringBuilder hex=new StringBuilder();for(int i=0;i<Math.min(body.length,40);i++)hex.append(String.format("%02x",body[i]&255));
        synchronized(recent){recent.addLast(java.time.LocalTime.now().withNano(0)+" "+name+" "+hex+(body.length>40?"… ("+body.length+")":""));while(recent.size()>80)recent.removeFirst();}
    }
    private static Map<String,Long> adders(Map<String,java.util.concurrent.atomic.LongAdder> map){var out=new TreeMap<String,Long>();map.forEach((k,v)->out.put(k,v.sum()));return out;}
    private static Map<String,Long> top(Map<String,AtomicLong> map){
        var rows=new ArrayList<>(map.entrySet());rows.sort((a,b)->Long.compare(b.getValue().get(),a.getValue().get()));
        var out=new LinkedHashMap<String,Long>();for(var row:rows.subList(0,Math.min(40,rows.size())))out.put(row.getKey(),row.getValue().get());return out;
    }
    Map<String,Object> metrics(){
        var m=new LinkedHashMap<String,Object>();m.put("loaded",true);m.put("protocol",protocol.toString());m.put("packets",kitByReal.size());m.put("sessions",sessions.get());
        m.put("droppedSceneObjects",RustChunks.droppedObjects.sum());m.put("entities",Map.of("skippedRecords",RustEntities.skippedRecords.get(),"skippedComponents",RustEntities.skippedComponents.get(),"skippedAttributes",RustEntities.skippedAttributes.get(),"rejectedBodies",RustEntities.rejectedBodies.get(),"reasons",top(RustEntities.reasons)));m.put("rpc",Map.of("converted",adders(RustRpc.converted),"dropped",adders(RustRpc.dropped)));m.put("unknownInputActions",new TreeMap<>(szserver.client.ClientPackets.rustUnknownActions));m.put("outgoing",Map.of("converted",top(RustOutgoing.converted),"failed",top(RustOutgoing.failed),"notes",top(RustOutgoing.notes)));m.put("incoming",Map.of("converted",top(RustIncoming.converted),"dropped",top(RustIncoming.dropped),"details",top(RustIncoming.details)));synchronized(recent){m.put("recent",new ArrayList<>(recent));}m.put("sent",top(sent));m.put("dropped",top(dropped));m.put("received",top(received));m.put("ignored",top(ignored));return m;
    }
}
