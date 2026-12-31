package szserver.net;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Entity and movement packets: kit layout -> Rust client layout. The scramble constants belong to one client build.
 * Methods return null when a body cannot be converted; unknown records in a batch are skipped and counted.
 */
public final class RustEntities {
    private RustEntities(){}

    /** Dropped records, dropped components, attributes without a Rust id. */
    public static final AtomicLong skippedRecords=new AtomicLong(),skippedComponents=new AtomicLong(),skippedAttributes=new AtomicLong(),rejectedBodies=new AtomicLong();

    /** Reasons for skipped data, and an optional sink for bodies that could not be converted. */
    public static final java.util.concurrent.ConcurrentHashMap<String,AtomicLong> reasons=new java.util.concurrent.ConcurrentHashMap<>();
    public static volatile java.util.function.BiConsumer<String,byte[]> failures;
    private static void reason(String why,byte[] kit){
        if(reasons.size()<96||reasons.containsKey(why))reasons.computeIfAbsent(why,k->new AtomicLong()).incrementAndGet();
        var sink=failures;if(sink!=null&&kit!=null)sink.accept(why,kit);
    }
    private static String why(RuntimeException e){return e instanceof Bad?e.getMessage():e.getClass().getSimpleName();}

    private static final class Bad extends RuntimeException{Bad(String m){super(m,null,false,false);}}

    private static final class In{
        final byte[] b;int p;final int end;
        In(byte[] b){this(b,0,b.length);}
        In(byte[] b,int p,int end){this.b=b;this.p=p;this.end=end;}
        int left(){return end-p;}
        void need(int n){if(n<0||left()<n)throw new Bad("short");}
        int u8(){need(1);return b[p++]&255;}
        int u16(){return u8()<<8|u8();}
        int i32(){return u16()<<16|u16();}
        byte[] take(int n){need(n);byte[] r=java.util.Arrays.copyOfRange(b,p,p+n);p+=n;return r;}
        int varint(){int r=0;for(int s=0;s<35;s+=7){int v=u8();r|=(v&127)<<s;if(v<128)return r;}throw new Bad("varint");}
        long varlong(){long r=0;for(int s=0;s<63;s+=7){int v=u8();r|=(long)(v&127)<<s;if(v<128)return r;}throw new Bad("varlong");}
    }
    private static final class Out extends ByteArrayOutputStream{
        Out u8(int v){write(v);return this;}
        Out u16(int v){write(v>>>8);write(v);return this;}
        Out i32(int v){return u16(v>>>16).u16(v);}
        Out put(byte[] v){write(v,0,v.length);return this;}
        Out varint(int v){if(v<0||v>=1<<28)throw new Bad("varint_range");while(v>127){write(v&127|128);v>>>=7;}write(v);return this;}
        Out varlong(long v){while((v&~127L)!=0){write((int)(v&127|128));v>>>=7;}write((int)v);return this;}
    }
    private static int ror(int v,int n){return Integer.rotateRight(v,n);}
    private static int ror8(int v,int n){v&=255;n&=7;return (v>>>n|v<<8-n)&255;}
    private static byte[] guarded(java.util.function.Supplier<byte[]> body){
        try{return body.get();}catch(Bad|IndexOutOfBoundsException|NegativeArraySizeException e){rejectedBodies.incrementAndGet();reason("body:"+why(e),null);return null;}
    }

    // scrambling, different in every client build
    /** Field order, constants and flag bits of one client build. Coordinates in 1/32 blocks, angles in 1/256 turns. */
    interface Build{
        void spawn(Out out,int id,int x,int y,int z,int yaw,int pitch);
        void position(Out out,int x,int y,int z);
        void move(Out out,int x,int y,int z);
        void rotation(Out out,int yaw,int pitch);
        /** flags: the R_ bits below. */
        byte[] record(int id,int flags,byte[] payload);
        byte[] batch(int tick,byte[] records);
    }
    /** Build b8656fe8. */
    static final Build FIRST=new Build(){
        public void spawn(Out out,int id,int x,int y,int z,int yaw,int pitch){
            out.i32(ror(x^0x4bcdd209,19));out.i32(id+0x126bb095);out.i32(ror(z^0xadee1b5c,21)-0x2dbc16f6);
            out.u8((yaw^9)+0x5e+0x6c);out.i32(ror(ror(y,12)-0x7d85858a,21));out.u8(ror8(pitch,5));
        }
        public void position(Out out,int x,int y,int z){out.u8(0x1f);out.i32(ror(x+0x14b721ce^0x8925d91a,5));out.i32(z+0x4638a8e0-0x008042f3);out.i32(ror(y^0xf5df6b8e,7)-0x012a5805);}
        public void move(Out out,int x,int y,int z){out.u8(0xa3);out.u8((x+0x48^0x79)-0x35);out.u8(y-0x62+0x04^0x7b);out.u8((z^0x54)-0x3a+0x14);}
        public void rotation(Out out,int yaw,int pitch){out.u8(0x3c);out.u8(ror8(yaw,6)-0x48+0x27);out.u8(pitch-0x55);}
        public byte[] record(int id,int flags,byte[] payload){return new Out().u8(0x45).varint(payload.length).u8(flags).i32(id-0xe2e2eb53).put(payload).toByteArray();}
        public byte[] batch(int tick,byte[] records){return new Out().u8(0).i32(tick-0x3eb5cfc4).varint(records.length).put(records).toByteArray();}
    };
    /** Build 1ae411a6 (stalzoner.exe 96c7a884). */
    static final Build SECOND=new Build(){
        public void spawn(Out out,int id,int x,int y,int z,int yaw,int pitch){
            out.i32(x+0xe35973d0);out.i32(id^0x5c1aa995);out.i32(z+0x81784fc7);out.u8(ror8(yaw^0x41,5));out.u8(ror8(pitch^0x09,4));out.i32(y^0x109ad5ab);
        }
        public void position(Out out,int x,int y,int z){out.u8(0xf4);out.i32((y^0x39d29d7d)-0x049be1c9^0x7da8f652);out.i32(ror((z^0x41251f1b)+0x348195e2,4));out.i32(ror(x,7));}
        public void move(Out out,int x,int y,int z){out.u8(0x8d);out.u8(ror8((z^0x01)-0xa7,5));out.u8(ror8(y-0x99,1));out.u8(ror8(x^0x97,3)-0x79);}
        public void rotation(Out out,int yaw,int pitch){out.u8(0xe9);out.u8((yaw-0xcb^0x07)-0x02);out.u8(ror8(pitch-0x3c^0x02,2));}
        public byte[] record(int id,int flags,byte[] payload){
            int f=(flags&R_ABS)!=0?1:0;if((flags&R_ATTR)!=0)f|=2;if((flags&R_ROT)!=0)f|=4;if((flags&R_REL)!=0)f|=8;if((flags&R_COMP)!=0)f|=(flags&R_SELF)!=0?16:16|64;
            if((flags&R_SNAP)!=0)f|=32;
            return new Out().u8(0x61).i32(id+0x26e6dfc3).varint(payload.length).u8(f+3).put(payload).toByteArray();
        }
        public byte[] batch(int tick,byte[] records){return new Out().u8(0xa0).varint(records.length).i32((tick-0xa3b479c8^0x7cb2f735)-0x02a74053).put(records).toByteArray();}
    };

    // spawn (kit 1309 and 1859)
    public static byte[] spawnPlayer(byte[] kitBody,Build build){return guarded(()->{In in=new In(kitBody);Out out=new Out();int n=in.u16();out.u16(n).put(in.take(n));spawnBlock(in,out,build);return out.toByteArray();});}
    public static byte[] spawnGeneric(byte[] kitBody,Build build){return guarded(()->{In in=new In(kitBody);Out out=new Out();out.u8(in.u8());spawnBlock(in,out,build);return out.toByteArray();});}
    private static void spawnBlock(In in,Out out,Build build){
        int yaw=in.u8()^26,y=in.i32()+(int)2315843772L,z=(in.i32()^0xc7a787d8)-716018694;
        int x=Integer.rotateLeft(in.i32()+1385050365,15),id=in.i32()+1630978953,pitch=ror8(in.u8()-211,5);
        build.spawn(out,id,x,y,z,yaw,pitch);
        byte[] payload=in.take(in.varint()),attributes=in.take(in.varint()),components=in.take(in.varint());
        if(in.left()!=0)throw new Bad("spawn_trailing");
        out.varint(payload.length).put(payload);
        byte[] converted=attributes.length==0?attributes:attributeList(new In(attributes));
        out.varint(converted.length).put(converted);
        // A full component snapshot is never sent by the server.
        if(components.length!=0)skippedComponents.incrementAndGet();
        out.varint(0);
    }

    // batch (kit 897)
    /** Kit record flags. */
    private static final int K_ABS=64,K_REL=32,K_ROT=8,K_ATTR=4,K_COMP=16,K_SNAP=1,K_SELF=2;
    /** Rust record flags. */
    private static final int R_ABS=0x04,R_REL=0x02,R_ROT=0x08,R_ATTR=0x40,R_COMP=0x10,R_SNAP=0x01,R_SELF=0x20;

    public static byte[] entityUpdateBatch(byte[] kitBody,Build build){return guarded(()->{
        In in=new In(kitBody);int tick,length,kind=in.u8()^10;
        switch(kind){
            case 0->{tick=(in.i32()^1976320645)-1861859542;length=in.varint();}
            case 1->{length=in.varint();tick=in.i32()+564612337;}
            case 2->{tick=ror(in.i32(),7)^420302514;length=in.varint();}
            default->throw new Bad("batch_template");
        }
        if(length!=in.left())throw new Bad("batch_length");
        Out records=new Out();int kept=0;
        while(in.left()>0){
            int flags,id,size;
            switch((byte)(ror8(in.u8(),6)+78)^115){
                case 0->{id=ror(in.i32()+582719528,2)+115771960;flags=in.u8()+8&255;size=in.varint();}
                case 1->{flags=ror8(in.u8()-29,4)-100&255;size=in.varint();id=in.i32()+759949868^-2010320524;}
                case 2->{flags=in.u8()-3&255;id=in.i32()^60586079;size=in.varint();}
                default->throw new Bad("record_template");
            }
            byte[] payload=in.take(size);
            byte[] record;
            try{record=record(flags,id,payload,build);}catch(Bad|IndexOutOfBoundsException|NegativeArraySizeException e){
                record=null;byte[] kit=new byte[payload.length+1];kit[0]=(byte)flags;System.arraycopy(payload,0,kit,1,payload.length);reason("record:"+why(e)+":flags"+flags,kit);
            }
            if(record==null){skippedRecords.incrementAndGet();continue;}
            records.put(record);kept++;
        }
        if(kept==0)return null;
        return build.batch(tick,records.toByteArray());
    });}

    private static byte[] record(int flags,int id,byte[] kit,Build build){
        if((flags&128)!=0)throw new Bad("record_flags");
        In in=new In(kit);Out out=new Out();int rust=0;
        if((flags&K_ABS)!=0){
            int x,y,z;
            switch((byte)(in.u8()-30)){
                case 0->{x=in.i32()+907468952^1329006569;y=ror(in.i32()+215747076,20)-780184435;z=in.i32()+882076271;}
                case 1->{z=in.i32()^967160060;y=in.i32()+1598565613;x=in.i32()^378669493;}
                case 2->{x=(in.i32()^1556360443^-500208110)+290209581;z=in.i32()+1033234161-652039367;y=in.i32()+2143134094+1164645214;}
                default->throw new Bad("position_template");
            }
            rust|=R_ABS;build.position(out,x,y,z);
        }
        if((flags&K_REL)!=0){
            int dx,dy,dz;
            switch((byte)(in.u8()-3)){
                case 0->{dx=ror8(in.u8()+107,3);dz=ror8(in.u8(),1)^7;dy=in.u8()+92-25+106;}
                case 1->{dz=in.u8()+125-90-113;dx=in.u8()^72;dy=in.u8()+113^81;}
                case 2->{dz=ror8(in.u8()-117+36,7);dx=in.u8()-32;dy=in.u8()-51-99^11;}
                default->throw new Bad("move_template");
            }
            rust|=R_REL;build.move(out,dx,dy,dz);
        }
        if((flags&K_ROT)!=0){
            int yaw,pitch;
            switch(ror8(in.u8(),1)){
                case 0->{pitch=in.u8()^98;yaw=ror8(in.u8()-115,6)-88;}
                case 1->{yaw=ror8(in.u8(),3)+78;pitch=ror8(in.u8(),2);}
                case 2->{pitch=in.u8()-92^80;yaw=in.u8()+2-63;}
                default->throw new Bad("rotation_template");
            }
            rust|=R_ROT;build.rotation(out,yaw,pitch);
        }
        if((flags&K_ATTR)!=0){
            // The attribute list has no length. When components follow, the end is found by trying.
            if((flags&K_COMP)==0){out.put(attributeList(in));rust|=R_ATTR;}
            else throw new Bad("attributes_with_components");
        }
        boolean self=(flags&K_SELF)!=0;
        if(self)rust|=R_SELF;
        if((flags&K_SNAP)!=0)rust|=R_SNAP;
        if((flags&K_COMP)!=0){
            byte[] components=components(in,self);
            if(components!=null){out.put(components);rust|=R_COMP;}
        }else if(in.left()!=0)throw new Bad("record_trailing");
        byte[] payload=out.toByteArray();
        // An empty record is kept: it advances the interpolation clock.
        return build.record(id,rust,payload);
    }

    // components
    /** The server sends animation (index 0, other entities) and gameplay effects (index 1, own player). */
    private static byte[] components(In in,boolean self){
        List<byte[]> kept=new ArrayList<>();List<Integer> index=new ArrayList<>();
        boolean last=false;
        while(!last){
            int head=in.varint(),component=head>>1;last=(head&1)!=0;
            byte[] body=component==0?(self?new byte[0]:animation(in,last)):component==1&&self?effects(in):null;
            if(body==null){skippedComponents.incrementAndGet();reason("component:"+component+(self?":self":":other"),null);break;}
            kept.add(body);index.add(component);
        }
        if(last&&in.left()!=0)throw new Bad("component_trailing");
        if(kept.isEmpty())return null;
        Out out=new Out();
        for(int i=0;i<kept.size();i++)out.varint(index.get(i)<<1|(i==kept.size()-1?1:0)).put(kept.get(i));
        return out.toByteArray();
    }
    /**
     * Same layout in both builds: bits 0..25 one byte each (bit 22 three); 26 {bool present; f32, UTF, bool, bool};
     * 27 ledge {bool present; bool absent; 6 f64 unless absent; f32}; 28 transition {bool present; 58 bytes};
     * 29 cable {bool present; UUID + 169 bytes}. PlayerAnimationPackets.component always writes 27..29.
     */
    private static byte[] animation(In in,boolean last){
        long mask=in.varlong();
        if(mask>>>30!=0)return null;
        int size=0;for(int bit=0;bit<26;bit++)if((mask>>bit&1)!=0)size+=bit==22?3:1;
        Out out=new Out().put(in.take(size));
        if((mask>>>26&1)!=0){
            int present=in.u8();byte[] head=out.toByteArray();
            if(present==0&&head.length>11&&head[0]==11)out.u8(1).i32(Float.floatToIntBits((head[11]&255)/255f*360-180)).u16(6).put("NONE_0".getBytes(java.nio.charset.StandardCharsets.UTF_8)).u8(0).u8(0); // drivers have no seat of their own
            else{out.u8(present);if(present!=0){out.put(in.take(4));int text=in.u16();out.u16(text).put(in.take(text)).put(in.take(2));}}
        }
        if((mask>>>27&1)!=0){int present=in.u8();out.u8(present);if(present!=0){int absent=in.u8();out.u8(absent).put(in.take(absent!=0?4:52));}}
        if((mask>>>28&1)!=0){int present=in.u8();out.u8(present);if(present!=0)out.put(in.take(58));}
        if((mask>>>29&1)!=0){
            int present=in.u8();
            if(present==0)out.u8(0);
            else if(last&&in.left()==185)out.u8(1).put(in.take(185));
            else{if(!last)return null;in.take(in.left());mask&=~(1L<<29);reason("animation:cable_left_out",null);}
        }
        byte[] body=out.toByteArray();
        return new Out().varlong(mask).put(body).toByteArray();
    }
    /** Rust inserted six factors: npc_attack_damage, wall_jump, double_jump, jump, vampirism, raven_coins. */
    static int factor(int kit){
        if(kit<0||kit>88)throw new Bad("factor");
        return kit<15?kit:kit<59?kit+1:kit<83?kit+3:kit+6;
    }
    private static byte[] effects(In in){
        Out out=new Out();int n=in.varint();out.varint(n);
        for(int i=0;i<n;i++){
            int present=in.u8();out.u8(present).varint(in.varint());
            if(present==0)continue;
            int bank=in.varint();out.varint(bank);
            for(int k=0;k<bank;k++)out.u8(factor(in.u8())).put(in.take(4));
            out.u8(in.u8());out.varint(in.varint());
            int tags=in.varint();out.varint(tags);
            for(int k=0;k<tags;k++){
                int tag=in.u8();out.u8(tag);
                switch(tag){
                    case 1->{out.put(in.take(4));out.varint(in.varint());}      // time {start, duration}, 250 ms units
                    case 2->out.put(in.take(2));                                // source item id
                    case 3->{int kind=in.u8();if(kind>1)throw new Bad("effect_instigator");out.u8(kind).put(in.take(kind==0?4:16));}
                    case 4,20->out.put(in.take(4));                             // max distance from instigator, reflected damage
                    case 5,8,9,10,13,15->{int s=in.u16();out.u16(s).put(in.take(s));}
                    case 6,12,14,16,17,18,19,21->out.u8(in.u8());
                    case 7->out.varint(factor(in.varint()));                    // damage reaction factor
                    case 11->out.varint(in.varint());
                    default->throw new Bad("effect_tag");
                }
            }
        }
        int suppressed=in.u8();out.u8(suppressed);                                      // optional list of suppressed effect ids
        if(suppressed!=0){int count=in.varint();out.varint(count);if(count>0){out.varint(in.varint());for(int k=0;k<count;k++)out.varint(in.varint());}}
        return out.toByteArray();
    }

    // attributes
    /** {first kit id, last kit id, offset to the Rust id}. */
    private static final int[][] IDS={{1,79,0},{80,127,1},{129,156,1},{157,158,2},{160,166,1},{167,205,4},{206,235,5},{236,261,6},{263,275,5},{276,299,7},{300,301,9},{302,305,12},{387,466,18},{467,468,23},{10001,10999,-10000}}; // 10000 + n: Rust id n written directly
    /** Value layout per kit id 1..305: digits = fixed size, G UUID, U UTF, N appearance stack, S item stack, C player card, V three floats, ? other. */
    private static final String CODECS="1244444S41114M122481U114UNNNU14S4U2824U421?228?2?44211NNNNNNNNNNNN4444484?2U2?11???42411211444111112112UU4GG4418UUG824?44U84GS1-??1112222?11821144484444V114?1-14442128844488811U888881S48?111?UU4?188S?111111U411411111111142121121111111CU4128U88888888118?U?2U111?-???????48882U1???812U2UUU44UU4412U14??8844";
    /** Rust only, "lt.ha" (bool) on the player. Without it every container is labelled empty. */
    static final int LOOT_ALLOWED=487;
    /** Rust only: tracked side quest. */
    static final int ACTIVE_SIDE_QUEST=158;
    /** Rust attribute id for a kit attribute id, or -1. */
    public static int attributeId(int kit){for(int[] r:IDS)if(kit>=r[0]&&kit<=r[1])return kit+r[2];return -1;}
    private static char codec(int kit){return kit>=1&&kit<=CODECS.length()?CODECS.charAt(kit-1):kit>=378&&kit<=386||kit==467?'U':kit==468?'1':kit>=387&&kit<=466?'8':kit==10080||kit==10000+LOOT_ALLOWED||kit==RustVoice.NEAR_ATTRIBUTE?'1':kit==10074?'L':kit==10068||kit==10069||kit==10000+ACTIVE_SIDE_QUEST?'4':kit==10075||kit==10077?'2':0;}

    /** Rust batch from the values of GamePackets.attributes; attributes without a Rust id are left out. Null when nothing remains. */
    public static byte[] attributes(int tick,int id,Map<Integer,byte[]> values,Build build){
        Map<Integer,byte[]> rust=new TreeMap<>();
        for(var e:values.entrySet()){
            int target=attributeId(e.getKey());if(target<0){skippedAttributes.incrementAndGet();continue;}
            byte[] v=e.getValue();rust.put(target,v==null?null:value(codec(e.getKey()),v));
        }
        if(rust.isEmpty())return null;
        Out list=new Out().varint(rust.size());
        rust.forEach((k,v)->{list.u16(k).u8(v==null?1:0);if(v!=null)list.put(v);});
        byte[] payload=list.toByteArray();
        return build.batch(tick,build.record(id,R_ATTR,payload));
    }
    private static byte[] value(char codec,byte[] kit){
        if(codec=='S')return RustOutgoing.stack(kit); // item stacks: property numbers differ
        if(codec!='N')return kit;
        byte[] firearm=firearm(kit);return firearm==null?kit:firearm;
    }

    private record Entry(int kit,byte[] value){}
    private static byte[] attributeList(In in){
        int n=in.varint();List<Entry> entries=new ArrayList<>();
        int[] budget={200_000};
        if(!parse(in,n,entries,budget))throw new Bad("attribute_values");
        in.p=in.end;
        Out body=new Out();int kept=0;
        for(Entry e:entries){
            int target=attributeId(e.kit);if(target<0){skippedAttributes.incrementAndGet();continue;}
            body.u16(target).u8(e.value==null?1:0);if(e.value!=null)body.put(value(codec(e.kit),e.value));kept++;
        }
        return new Out().varint(kept).put(body.toByteArray()).toByteArray();
    }
    /** Item values have no length: possible lengths are tried until the list fits exactly. */
    private static boolean parse(In in,int n,List<Entry> done,int[] budget){
        if(n==0)return in.left()==0;
        if(in.left()<3||--budget[0]<0)return false;
        int start=in.p,kit=in.u16(),absent=in.u8();char codec=codec(kit);
        if(codec==0||absent>1){in.p=start;return false;}
        int at=in.p;
        if(absent==1){
            done.add(new Entry(kit,null));if(parse(in,n-1,done,budget))return true;
            done.remove(done.size()-1);in.p=start;return false;
        }
        for(int length:lengths(codec,in)){
            if(length>in.end-at)continue;
            in.p=at;done.add(new Entry(kit,in.take(length)));
            if(parse(in,n-1,done,budget))return true;
            done.remove(done.size()-1);
        }
        in.p=start;return false;
    }
    private static int[] lengths(char codec,In in){
        int at=in.p,left=in.left();
        switch(codec){
            case '1':case '2':case '4':case '8':return new int[]{codec-'0'};
            case 'G':return new int[]{16};case 'V':return new int[]{12};
            case 'L':{ // int count, then UTF strings
                if(left<4)return new int[0];int count=java.nio.ByteBuffer.wrap(in.b,at,4).getInt(),p=at+4;if(count<0||count>4096)return new int[0];
                for(int i=0;i<count;i++){if(p+2>in.end)return new int[0];p+=2+((in.b[p]&255)<<8|in.b[p+1]&255);}
                return p<=in.end?new int[]{p-at}:new int[0];
            }
            case 'M':{ // NPC animation: float start, UTF library, UTF name
                if(left<6)return new int[0];int p=at+4;
                for(int i=0;i<2;i++){if(p+2>in.end)return new int[0];p+=2+((in.b[p]&255)<<8|in.b[p+1]&255);}
                return p<=in.end?new int[]{p-at}:new int[0];
            }
            case 'U':return left<2?new int[0]:new int[]{2+((in.b[at]&255)<<8|in.b[at+1]&255)};
            case 'C':return left<2?new int[0]:new int[]{card(in.b[at+1]&255)};
            case 'N':{
                List<Integer> r=new ArrayList<>();
                int f=firearmLength(in.b,at,in.end),a=namesLength(in.b,at,in.end);
                if(a>0)r.add(a+7);                    // armour: 2 names, durability, 2 attachments, 1 byte
                if(f>0)r.add(f);
                if(a>0)r.add(a+4);                    // backpack, melee: 2 names, 2 attachments
                r.add(7);r.add(9);r.add(11);          // no state, i16 state, i32 or f32 state
                return r.stream().mapToInt(Integer::intValue).toArray();
            }
            case 'S':{ // a property of the item can look like the next attribute, so the lengths its layout gives come first
                if(left>0&&in.b[at]==0)return new int[]{1};
                var r=RustOutgoing.stackLengths(in.b,at,in.end);for(int length:range(11,left))r.add(length);
                return r.stream().mapToInt(Integer::intValue).toArray();
            }
            default:return range(1,left);
        }
    }
    private static int[] range(int from,int to){if(to<from)return new int[0];int[] r=new int[to-from+1];for(int i=0;i<r.length;i++)r[i]=from+i;return r;}
    private static int card(int flags){return 2+((flags&1)!=0?2:0)+((flags&2)!=0?6:0)+((flags&4)!=0?7:0)+8*Integer.bitCount(flags&0x70);}
    /** Length of {item id, 3 flags, name, name}, or -1. */
    private static int namesLength(byte[] b,int at,int end){
        int p=at+7;for(int i=0;i<2;i++){if(p>=end)return -1;int n=b[p++];if(n<-1)return -1;p+=Math.max(0,n);}
        return p<=end?p-at:-1;
    }
    /** Length of a firearm appearance {item id, 3 flags, name, count, count*(slot, short), short, short}, or -1. */
    private static int firearmLength(byte[] b,int at,int end){
        int p=at+7;if(p>=end)return -1;
        int n=b[p++];if(n<-1)return -1;p+=Math.max(0,n);if(p>=end)return -1;
        int count=b[p++];if(count<0||count>21)return -1;
        for(int i=0;i<count;i++){if(p+3>end||b[p]<-3||b[p]>17)return -1;p+=3;}
        return p+4<=end?p+4-at:-1;
    }
    /** Rust needs one more i16 after a motif attachment (slot -2). Null when the value is not a firearm. */
    private static byte[] firearm(byte[] b){
        if(firearmLength(b,0,b.length)!=b.length)return null;
        int p=8+Math.max(0,b[7]),count=b[p++];boolean motif=false;
        for(int i=0;i<count;i++)motif|=b[p+3*i]==-2;
        if(!motif)return null;
        Out out=new Out();out.write(b,0,p);
        for(int i=0;i<count;i++,p+=3){out.write(b,p,3);if(b[p]==-2)out.u16(0);}
        out.write(b,p,b.length-p);return out.toByteArray();
    }

    // movement (kit 449 and 890)
    /**
     * Kit, 32 bytes: bool disableSprint, f speed, bool disableJump, f staminaCapacity, f, f staminaCost, 2 bytes, f gravity, f sprint, f secondary.
     * Rust, 40 bytes: jump factor before gravity, 4 bytes after secondary. Added values are the client defaults:
     * jump 1.0, double and wall jump 0 % (off), two input locks off.
     */
    public static byte[] movementConfiguration(byte[] kit){
        if(kit.length!=32)throw new Bad("movement_configuration");
        ByteBuffer out=ByteBuffer.allocate(40);
        return out.put(kit,0,20).putFloat(1f).put(kit,20,12).putInt(0).array();
    }
    public static byte[] movementUpdate(byte[] kitBody){return guarded(()->{
        if(kitBody.length==9&&kitBody[8]!=0)return kitBody.clone();
        if(kitBody.length!=41||kitBody[8]!=0)throw new Bad("movement_update");
        In in=new In(kitBody);return new Out().put(in.take(9)).put(movementConfiguration(in.take(32))).toByteArray();
    });}
    public static byte[] syncMovementState(byte[] kitBody){return guarded(()->{
        In in=new In(kitBody);byte[] head=in.take(8);byte[] state=in.take(in.i32()),configuration=in.take(32);int reason=in.u8();
        if(in.left()!=0)throw new Bad("sync_trailing");
        byte[] converted=movementState(state);
        return new Out().put(head).i32(converted.length).put(converted).put(movementConfiguration(configuration)).u8(reason).toByteArray();
    });}
    /** 8 double, 4 int or float, b flag, D and I counted lists, ? optional (0 = present), U UTF, + flag that only Rust has. */
    private static final String STATE="888888"+"44"+"888888"+"44"+"888"+"b8bbbbb"+"4"+"44"+"88"+"4"+"44"+"4"+"8b4"+"DI"+"848488"+"b8b"+"8888"+"4"+"+"
        +"?48"+"844"+"?24"+"?24"+"4444"+"?32"+"888888"+"888"+"4444"+"8"+"?32"+"88"+"b4"+"?96"+"4b"+"?24"+"4Ub8"+"884"+"88"+"M"+"88"+"L"+"bb44b8b44444"+"?24";
    static byte[] movementState(byte[] kit){
        In in=new In(kit);Out out=new Out();
        for(int i=0;i<STATE.length();i++){char c=STATE.charAt(i);switch(c){
            case '8'->out.put(in.take(8));
            case '4'->out.put(in.take(4));
            case 'b'->out.u8(in.u8());
            case 'D','I'->{int n=in.i32();if(n<0||n>4096)throw new Bad("state_list");out.i32(n).put(in.take(n*(c=='D'?8:4)));}
            case 'L'->{int n=in.i32();if(n<0||n>4096)throw new Bad("state_boxes");out.i32(n).put(in.take(n*48));}
            case 'U'->{int n=in.u16();out.u16(n).put(in.take(n));}
            case '+'->out.u8(0);
            case '?'->{int size=Integer.parseInt(STATE.substring(i+1,i+3));i+=2;int absent=in.u8();out.u8(absent);if(absent==0)out.put(in.take(size));}
            case 'M'->{int absent=in.u8();out.u8(absent);if(absent==0)throw new Bad("state_climb");}
            default->throw new IllegalStateException();
        }}
        if(in.left()!=0)throw new Bad("state_trailing");
        return out.toByteArray();
    }
}
