package szserver.net;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.UnaryOperator;

/**
 * Server-to-client bodies: kit layout -> Rust client layout. See also RustChunks, RustEntities and RustRpc.
 * A body that does not parse gives null (not sent) and is counted in {@link #failed}.
 */
public final class RustOutgoing {
    private RustOutgoing(){}

    /** By packet name: converted bodies, bodies that did not parse, notes. */
    public static final Map<String,AtomicLong> converted=new ConcurrentHashMap<>(),failed=new ConcurrentHashMap<>(),notes=new ConcurrentHashMap<>();
    private static void count(Map<String,AtomicLong> map,String key){if(map.size()<256||map.containsKey(key))map.computeIfAbsent(key,k->new AtomicLong()).incrementAndGet();}

    /** Zstd decompression of one frame; null = PacketInventoryContents passes unchanged. */
    public static volatile UnaryOperator<byte[]> decompress;
    /** Converts one scene object record; null = PacketXFCGameObjectsSync is not sent. */
    public static volatile UnaryOperator<byte[]> sceneObject;

    /** Packets with a different layout and no converter. */
    public static Set<String> withhold(){return Set.of("PacketGameObjectMassUpdate");}

    private static final class Bad extends RuntimeException{Bad(String m){super(m,null,false,false);}}
    private static final byte[] NO_UUID=new byte[16];
    /** Texts, seconds, what happens at the end, colours: the values of the client itself. */
    private static final byte[] BORDER_WARNING=Wire.bytes(o->{o.writeInt(2);o.writeUTF("stalker.hud.worldborder.warning.1");o.writeUTF("stalker.hud.worldborder.warning.2");o.writeInt(10);o.writeInt(0);o.writeInt(0xFF5061);o.writeInt(0xFF0000);});

    /** The same array when nothing changes, null when the packet must not be sent. */
    public static byte[] convert(String simpleName,byte[] kitBody){
        if(kitBody==null)return null;
        if(withhold().contains(simpleName)){count(failed,simpleName);return null;}
        byte[] result=switch(simpleName){
            case "PacketFCReloadStart"->reloadStart(kitBody,null);
            case "PacketFCInjury"->kitBody.length==9?join(kitBody,new byte[]{0x3f,(byte)0x80,0,0,0x3f,(byte)0x80,0,0}):null;
            case "PacketWorldBorderState"->kitBody.length==4?join(kitBody,BORDER_WARNING):null;
            case "PacketFCShoot"->kitBody.length==9?join(kitBody,new byte[1]):null;
            case "PacketUserProfile"->userProfile(kitBody);
            case "PacketBCPlayerShopSnapshot"->join(kitBody,new byte[]{1});
            case "PacketBCPartySync"->partySync(kitBody);
            case "PacketFCOpenPersonalStorage"->openPersonalStorage(kitBody,0);
            case "PacketFCInventorySetStack"->stacks(simpleName,SET_STACK,kitBody);
            case "PacketInventoryContents"->inventoryContents(kitBody);
            case "PacketAdminInvSetItem"->stacks(simpleName,ADMIN_ITEM,kitBody);
            case "PacketFCOpenNpcVendor"->stacks(simpleName,VENDOR,kitBody);
            case "PacketFCBarterOpen"->stacks(simpleName,BARTER,kitBody);
            case "PacketXFCGameObjectsSync"->gameObjects(kitBody);
            case "PacketXGameObjectUpdateAttributes"->guarded(simpleName,()->RustChunks.attributeUpdate(kitBody));
            case "PacketXFCGameObjectsUpdateBehaviour","PacketXFCGameObjectKill"->guarded(simpleName,()->RustChunks.leadingId(kitBody));
            case "PacketXFCGameObjectEvent"->guarded(simpleName,()->RustChunks.objectEvent(kitBody));
            default->kitBody;
        };
        if(result==null)count(failed,simpleName);else if(result!=kitBody)count(converted,simpleName);
        return result;
    }

    // reload
    /**
     * kit {i32 entity; 3 f32; stack; 3 bool; i32; UTF} -> Rust {i32 entity; UUID item; rest unchanged}.
     * Entity 0 (the receiver) needs the UUID of the weapon in hand; null is fine for others.
     */
    public static byte[] reloadStart(byte[] kitBody,UUID item){return guarded("PacketFCReloadStart",()->{
        if(kitBody.length<28)throw new Bad("short");
        if(item==null&&(kitBody[0]|kitBody[1]|kitBody[2]|kitBody[3])==0)count(notes,"reload_without_item_uuid");
        byte[] rest=remap(RELOAD,kitBody);if(rest==null)return null;
        return join(Arrays.copyOf(rest,4),item==null?NO_UUID:uuid(item),Arrays.copyOfRange(rest,4,rest.length));
    });}

    // profile, party, storage, scene objects
    /**
     * Pinned achievements and stats become "display bars" {i32 type (0 stats, 1 achievement, 2 items); UTF list; stack list}.
     * Added fields of unknown meaning: i32 before the bars, bool after the hide-stats flag, blob at the end.
     */
    public static byte[] userProfile(byte[] kitBody){return userProfile(kitBody,false);}
    /** Build 96c7a884: the bars stand behind the achievements; after them {blob; i32; blob; i32; blob}. */
    public static byte[] laterUserProfile(byte[] kitBody){return userProfile(kitBody,true);}
    private static byte[] userProfile(byte[] kitBody,boolean later){return guarded("PacketUserProfile",()->{
        In in=new In(kitBody);Out out=new Out();
        out.put(in.utf()).put(in.utf()).i32(0);
        List<byte[]> achievements=in.utfs(),stats=in.utfs();
        Out bars=new Out();bars.i32((stats.isEmpty()?0:1)+(achievements.isEmpty()?0:1));
        if(!stats.isEmpty())bar(bars,0,stats);
        if(!achievements.isEmpty())bar(bars,1,achievements);
        if(!later)out.put(bars.toByteArray());
        out.put(in.utf()).put(in.utf()).put(in.utf()).put(in.take(5));      // faction, two texts, rank, flag
        for(int i=0;i<6;i++)out.put(in.optionalBlob());                      // equipment
        out.put(in.optional(12)).put(in.take(4)).put(in.optionalBlob());
        out.put(in.utf()).put(in.utf()).put(in.utf()).put(in.take(1));
        out.put(in.blob()).put(in.take(1)).put(new byte[1]);                 // stats, hide stats, added flag
        out.put(in.blob()).put(in.take(1));                                  // achievements, hide achievements
        if(later)out.put(bars.toByteArray()).put(in.blob()).put(new byte[16]);
        else out.put(in.blob()).i32(0);                                      // card, added blob
        in.end();return out.toByteArray();
    });}
    private static void bar(Out out,int type,List<byte[]> entries){out.i32(type).i32(entries.size());for(byte[] e:entries)out.put(e);out.i32(0);}

    /** Rust has no text after a member's location. */
    public static byte[] partySync(byte[] kitBody){return guarded("PacketBCPartySync",()->{
        In in=new In(kitBody);Out out=new Out();out.put(in.take(12));
        int invited=in.size();out.i32(invited);for(int i=0;i<invited;i++)out.put(in.utf());
        int members=in.size();out.i32(members);
        for(int i=0;i<members;i++){
            int absent=in.bool();out.u8(absent);if(absent==0)out.put(in.utf());
            out.put(in.utf()).put(in.utf()).put(in.optional(16));
            absent=in.bool();out.u8(absent);if(absent==0){int from=in.p;text(in);out.put(Arrays.copyOfRange(in.b,from,in.p));}
            in.utf();
            out.put(in.take(7)).put(in.blob());
        }
        out.put(in.utf());in.end();return out.toByteArray();
    });}

    /** kit {page, status bits, window} -> Rust {page, status bits, request id, window};
        request id = second int of PacketCFOpenPersonalStorageRequest. */
    public static byte[] openPersonalStorage(byte[] kitBody,int requestId){return guarded("PacketFCOpenPersonalStorage",()->{
        if(kitBody.length!=12)throw new Bad("storage_size");
        return new Out().put(Arrays.copyOf(kitBody,8)).i32(requestId).put(Arrays.copyOfRange(kitBody,8,12)).toByteArray();
    });}

    /** {i32 world; bool compact; i32 n; n * (varint length, object)} */
    private static byte[] gameObjects(byte[] kitBody){
        UnaryOperator<byte[]> object=sceneObject;if(object==null){count(notes,"scene_object_converter_missing");return null;}
        return guarded("PacketXFCGameObjectsSync",()->{
            In in=new In(kitBody);Out out=new Out();out.put(in.take(4));
            if(in.bool()!=0)throw new Bad("objects_compact");
            int n=in.size();List<byte[]> kept=new ArrayList<>();
            for(int i=0;i<n;i++){byte[] o=object.apply(in.take(in.varint()));if(o!=null)kept.add(o);else count(notes,"scene_object_dropped");}
            in.end();if(kept.isEmpty())return null;
            out.u8(0).i32(kept.size());for(byte[] o:kept)out.varint(o.length).put(o);
            return out.toByteArray();
        });
    }

    // item stacks
    /*
     * Item properties use numeric keys. Rust has one more (keep_special_weapon_without_ammo = 32), so kit keys
     * 32..58 become 33..59. The rest of a stack is equal.
     */
    static int propertyId(int kit){return kit>=32&&kit<=58?kit+1:kit;}
    private static final String PROPERTY=szserver.inventory.StackProperties.TYPES;

    /** ItemStack.properties() {i8 n; n * (i8 key, value)} with Rust keys. */
    public static byte[] properties(byte[] kitProperties){return guarded("properties",()->{
        In in=new In(kitProperties);List<Integer> patches=new ArrayList<>();propertyList(in,patches);in.end();
        return patch(kitProperties,patches);
    });}
    /** One nullable stack {bool present; i16 id; i32 count; i16; bool state; ...}, e.g. hand attribute 126. */
    public static byte[] stack(byte[] kitStack){return stacks("stack","S",kitStack);}

    private static void propertyList(In in,List<Integer> patches){
        int n=(byte)in.u8();
        for(int i=0;i<n;i++){
            int at=in.p,key=in.u8();if(key<1||key>58)throw new Bad("property_key");
            if(propertyId(key)!=key)patches.add(at);
            switch(PROPERTY.charAt(key-1)){
                case 'B'->in.take(1);case 'b'->in.bool();case 'i','f'->in.take(4);case 'l'->in.take(8);case 'u'->in.take(16);
                case 'U'->in.text();case 'L'->{int k=in.size();for(int j=0;j<k;j++)in.text();}
                default->throw new Bad("property_type");
            }
        }
    }
    /** Artefact bonuses are places in a table; Rust has npc_attack_damage, wall_jump, double_jump, jump_bonus, vampirism and raven_coins in between. */
    static int bonusId(int kit){return kit<15?kit:kit<59?kit+1:kit<83?kit+3:kit+6;}
    private static byte[] bonuses(byte[] body,List<Integer> places){
        if(places.isEmpty())return body;byte[] out=body.clone();
        for(int at:places){var b=java.nio.ByteBuffer.wrap(out);b.putInt(at,bonusId(b.getInt(at)));}
        return out;
    }
    private static byte[] patch(byte[] body,List<Integer> patches){return patch(body,patches,List.of());}
    private static byte[] patch(byte[] body,List<Integer> patches,List<Gap> gaps){
        if(patches.isEmpty()&&gaps.isEmpty())return body;
        byte[] out=body.clone();for(int at:patches)out[at]=(byte)propertyId(out[at]&255);if(gaps.isEmpty())return out;
        Out grown=new Out();int from=0;for(var g:gaps){grown.put(Arrays.copyOfRange(out,from,g.at())).put(g.put());from=g.at()+g.cut();}
        return grown.put(Arrays.copyOfRange(out,from,out.length)).toByteArray();
    }
    /**
     * ItemStateVisualModifier: kit {bool locked}, Rust {bool locked, bool override_progress, i16 userProgress, i16 packedData}.
     * Other one-byte states do not change, so the item type decides.
     */
    private static final int SKIN_GROWTH=5;
    /** Item ids of the *_style and *_motif types, set at start. */
    public static volatile java.util.function.IntPredicate skin=id->false;
    /**
     * ItemStateScanner: kit {float energy, UUID owner or none}, Rust {float energy, bool, i32 n, n * (byte, stack), text or none, 3 * bool}.
     * Everything after the energy is replaced by "nothing".
     */
    private static final byte[] SCANNER={0, 0,0,0,0, 1, 0,0,0};
    public static volatile java.util.function.IntPredicate scanner=id->false;
    /** At this place "cut" bytes are left out and others put in. */
    private record Gap(int at,int cut,byte[] put){}

    /*
     * Layout language: b bool, B byte, h short, i int/float, l long/double, I instant (12), u UUID, U text, N blob,
     * T nullable text component, S nullable stack (bool present), ?x nullable (bool ABSENT), !x optional (bool PRESENT),
     * *x list (i32 count), (..) group, @ inventory contents, A number of an artefact bonus, K text or number.
     */
    private static final String SET_STACK="hh!Si",ADMIN_ITEM="i?S",RELOAD="iiiiSbbbiU",
        LIMIT="i?(li)?(BBBi)?i?i",PRICE="Ub",
        VENDOR="iUi*(SUiU*T?("+LIMIT+")ib"+PRICE+")*(SUii?("+LIMIT+")U"+PRICE+")*(SiU*T?("+LIMIT+")i)*(Ui)b?("+PRICE+")?*Ubi",
        BARTER="bib*(*QUl)bbiQUU"+LIMIT+"i"+LIMIT+"iiii?("+LIMIT+")*Tb?U?U*(Sii)i";
    private static final String TAIL="u?i?U";
    /**
     * Item state layouts, own fields before the shared tail, most specific first. The class depends on the item id,
     * so layouts are tried until the packet fits and the result is cached per id.
     */
    private static final String[] STATES={
        "b?u*(BS)il?UbUiibb?SBi?Siibb","*(BS)il?UbUiibb?SBi?Siibb",      // firearm with extra part, firearm
        "ibii*Aii?Iiil?Ii?Ui?U?U",                                   // artefact
        "*(BS)il?Ub?UUiiiBbb",                                         // armour
        "ibb?U?u?uii?Ui?Uilb*(BS)il?Ubbb","?U?u?uii?Ui?Uilb*(BS)il?Ubbb","?Ui?u?Ui?U?ui*(BS)il?Ubbb","?U?u?I*(BS)il?Ubbb",
        "*(BS)il?Ubbb",                                                // melee weapon, backpack
        "?Siilbbbb?u","iilbbbb?u","ilbbbb?u",                          // launcher, sight, attachment
        "?(Uii)?(Uii)?(Uii)",                                          // weapon module
        "BUBii*(Kl)iih*Q*Q","*QiITT","?S?(ii)","?u?(iii)",               // bureau task, refundable, unexplored, safe key
        "iiii*i","?U?*Sb","*(Ui)","*(iS)","*(BS)","?uiN","UU","biu","iii","li","i?u","il","ii","?U","U","l","i","b",""};
    private static final Map<Integer,Integer> KNOWN=new ConcurrentHashMap<>();
    private static final int MAX_RUNS=20000;

    /** Renumbers the item properties of a body; the same array when there are none. */
    private static byte[] remap(String layout,byte[] body){
        int[] choice=new int[256];Arrays.fill(choice,0);
        for(int run=0;run<MAX_RUNS;run++){
            Match m=new Match(body,choice);
            try{
                m.run(layout,0,layout.length());m.in.end();
                for(int i=0;i<m.items.size()&&KNOWN.size()<20000;i++)KNOWN.put(m.items.get(i),m.picked.get(i));
                return patch(bonuses(body,m.bonuses),m.patches,m.gaps);
            }catch(Bad|IndexOutOfBoundsException|NegativeArraySizeException miss){
                choice=m.choice;int last=m.states-1;
                while(last>=0&&++choice[last]>=STATES.length){choice[last]=0;last--;}
                if(last<0)return null;
                Arrays.fill(choice,last+1,choice.length,0);
            }
        }
        return null;
    }
    /** Possible lengths of the stack that starts here, from its own layout. */
    static java.util.Set<Integer> stackLengths(byte[] body,int at,int end){
        var found=new java.util.LinkedHashSet<Integer>();byte[] rest=Arrays.copyOfRange(body,at,end);int[] choice=new int[256];
        for(int run=0;run<500;run++){
            Match m=new Match(rest,choice);
            try{m.stack();found.add(m.in.p);}catch(Bad|IndexOutOfBoundsException|NegativeArraySizeException miss){}
            choice=m.choice;int last=m.states-1;
            while(last>=0&&++choice[last]>=STATES.length){choice[last]=0;last--;}
            if(last<0)break;
            Arrays.fill(choice,last+1,choice.length,0);
        }
        return found;
    }
    /** A body that does not fit its layout is passed on unchanged. */
    private static byte[] stacks(String name,String layout,byte[] body){
        byte[] out=remap(layout,body);if(out==null){count(notes,name+":layout");return body;}return out;
    }
    private static final class Match{
        final In in;final List<Gap> gaps=new ArrayList<>();final List<Integer> patches=new ArrayList<>(),bonuses=new ArrayList<>(),items=new ArrayList<>(),picked=new ArrayList<>();int[] choice;int states;
        Match(byte[] body,int[] choice){in=new In(body);this.choice=choice;}
        void run(String s,int from,int to){for(int p=from;p<to;)p=one(s,p,true);}
        /** Reads or skips one element, returns the position after it. */
        int one(String s,int p,boolean read){
            char c=s.charAt(p);
            if(c=='('){int e=close(s,p);if(read)run(s,p+1,e);return e+1;}
            if(c=='?'){boolean present=read&&in.bool()==0;return one(s,p+1,present);}
            if(c=='!'){boolean present=read&&in.bool()!=0;return one(s,p+1,present);}
            if(c=='*'){int end=one(s,p+1,false);if(read){int n=in.size();for(int i=0;i<n;i++)one(s,p+1,true);}return end;}
            if(read)switch(c){
                case 'b'->in.bool();case 'B'->in.take(1);case 'h'->in.take(2);case 'i'->in.take(4);case 'l'->in.take(8);case 'I'->in.take(12);case 'u'->in.take(16);
                case 'U'->in.text();case 'N'->in.blob();case 'A'->{bonuses.add(in.p);in.take(4);}case 'K'->{if(in.bool()==0)in.text();else in.take(4);}case 'T'->text(in);
                case 'Q'->{if(in.i32()>=0){in.take(8);in.blob();}}
                case 'S'->stack();
                case '@'->{in.take(1);int n=in.take(2)[0]<<8|in.b[in.p-1]&255;if(n<0||n*5>in.left())throw new Bad("contents");in.take(n*4);for(int i=0;i<n;i++)stack();}
                default->throw new Bad("layout");
            }
            return p+1;
        }
        private static int close(String s,int p){int depth=0;for(;;p++){char c=s.charAt(p);if(c=='(')depth++;else if(c==')'&&--depth==0)return p;}}
        void stack(){
            if(in.bool()==0)return;
            int id=in.take(2)[0]<<8|in.b[in.p-1]&255;in.take(6);
            if(in.bool()!=0){
                if(skin.test(id)){in.bool();gaps.add(new Gap(in.p,0,new byte[SKIN_GROWTH]));run(TAIL,0,TAIL.length());propertyList(in,patches);return;}
                if(scanner.test(id)){in.take(4);int from=in.p;run("?u",0,2);gaps.add(new Gap(from,in.p-from,SCANNER));run(TAIL,0,TAIL.length());propertyList(in,patches);return;}
                int k=states++;if(k>=choice.length)choice=Arrays.copyOf(choice,k*2);
                Integer known=KNOWN.get(id);int pick=choice[k];
                if(known!=null)pick=pick==0?known:pick<=known?pick-1:pick;      // cached layout first
                items.add(id);picked.add(pick);
                run(STATES[pick],0,STATES[pick].length());
                run(TAIL,0,TAIL.length());
            }
            propertyList(in,patches);
        }
    }

    /** {i16 owner, i16 sequence, i32 length, zstd{u8 aggregate, i16 n, n * address, n * stack}}. */
    public static byte[] inventoryContents(byte[] kitBody){
        UnaryOperator<byte[]> open=decompress;if(open==null){count(notes,"inventory_contents_not_checked");return kitBody;}
        return guarded("PacketInventoryContents",()->{
            In in=new In(kitBody);byte[] head=in.take(4),frame=in.take(in.i32());in.end();
            byte[] raw=open.apply(frame),fixed=remap("@",raw);
            if(fixed==null){count(notes,"inventory_contents_layout");return kitBody;}
            if(fixed==raw)return kitBody;
            byte[] packed=zstdRaw(fixed);return new Out().put(head).i32(packed.length).put(packed).toByteArray();
        });
    }
    /** Zstd frame of uncompressed blocks: 32-bit content size, single segment, no checksum. */
    static byte[] zstdRaw(byte[] data){
        Out out=new Out();out.i32(0x28b52ffd).u8(0xa0).le(data.length,4);
        for(int p=0;;){
            int n=Math.min(131072,data.length-p);boolean last=p+n==data.length;
            out.le(n<<3|(last?1:0),3).put(Arrays.copyOfRange(data,p,p+n));p+=n;if(last)return out.toByteArray();
        }
    }

    /** Nullable text component: i8 type (negative = none), i8 colour, body. */
    private static void text(In in){
        int type=(byte)in.u8();if(type<0)return;in.take(1);
        switch(type){
            case 0->in.text();
            case 1->{in.text();int n=in.size();for(int i=0;i<n;i++)if(in.bool()!=0)text(in);else in.text();n=in.size();for(int i=0;i<n;i++){in.take(4);in.text();}}
            case 2->{in.take(6);in.blob();}
            case 3->{int n=in.u8();if((n&128)!=0)in.text();for(int i=0;i<(n&127);i++){in.text();in.text();}}
            default->throw new Bad("text_type");
        }
    }

    // animation component
    /**
     * Animation component of PacketFCEntityUpdateBatch (other entities), same layout in both builds.
     * rest = remaining payload. The cable state (bit 29) has no length, so it is readable only when it comes last.
     * Mode 6 (SUPER_SPRINT) does not exist in Rust and becomes 0. Null = not readable.
     */
    public static byte[] animation(byte[] rest,boolean last){return guarded("animation",()->{
        In in=new In(rest);long mask=in.varlong();if(mask>>>30!=0)throw new Bad("animation_mask");
        int modeAt=-1;
        for(int bit=0;bit<26;bit++)if((mask>>bit&1)!=0){if(bit==2)modeAt=in.p;in.take(bit==22?3:1);}
        if((mask>>26&1)!=0&&in.bool()!=0){in.take(4);in.text();in.bool();in.bool();}
        if((mask>>27&1)!=0&&in.bool()!=0){if(in.bool()==0)in.take(48);in.take(4);}
        if((mask>>28&1)!=0&&in.bool()!=0)in.take(58);
        if((mask>>29&1)!=0&&in.bool()!=0){if(!last||in.left()<185)throw new Bad("animation_cable");in.take(in.left());}
        byte[] out=Arrays.copyOf(rest,in.p);if(modeAt>=0&&(out[modeAt]&255)>5)out[modeAt]=0;
        return out;
    });}

    private interface Body{byte[] get();}
    private static byte[] guarded(String name,Body body){
        try{return body.get();}catch(RuntimeException|StackOverflowError bad){count(notes,name+":"+(bad instanceof Bad?bad.getMessage():bad.getClass().getSimpleName()));return null;}
    }
    private static byte[] uuid(UUID v){Out o=new Out();long h=v.getMostSignificantBits(),l=v.getLeastSignificantBits();return o.i32((int)(h>>>32)).i32((int)h).i32((int)(l>>>32)).i32((int)l).toByteArray();}
    private static byte[] join(byte[]... parts){Out o=new Out();for(byte[] p:parts)o.put(p);return o.toByteArray();}
    private static final class In{
        final byte[] b;int p;
        In(byte[] b){this.b=b;}
        int left(){return b.length-p;}
        byte[] take(int n){if(n<0||n>left())throw new Bad("short");byte[] r=Arrays.copyOfRange(b,p,p+n);p+=n;return r;}
        int u8(){if(left()<1)throw new Bad("short");return b[p++]&255;}
        int bool(){int v=u8();if(v>1)throw new Bad("bool");return v;}
        int i32(){byte[] v=take(4);return (v[0]&255)<<24|(v[1]&255)<<16|(v[2]&255)<<8|v[3]&255;}
        int size(){int n=i32();if(n<0||n>left())throw new Bad("count");return n;}
        int varint(){int r=0;for(int s=0;s<35;s+=7){int v=u8();r|=(v&127)<<s;if(v<128)return r;}throw new Bad("varint");}
        long varlong(){long r=0;for(int s=0;s<63;s+=7){int v=u8();r|=(long)(v&127)<<s;if(v<128)return r;}throw new Bad("varlong");}
        byte[] utf(){int from=p;take((u8()<<8|u8()));return Arrays.copyOfRange(b,from,p);}
        /** Requires valid UTF-8, keeps wrong layouts from matching. */
        void text(){byte[] v=utf();try{StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(v,2,v.length-2));}catch(java.nio.charset.CharacterCodingException e){throw new Bad("utf8");}}
        List<byte[]> utfs(){int n=size();List<byte[]> r=new ArrayList<>();for(int i=0;i<n;i++)r.add(utf());return r;}
        byte[] blob(){int from=p,n=i32();if(n>0)take(n);return Arrays.copyOfRange(b,from,p);}
        byte[] optional(int n){int from=p;if(bool()==0)take(n);return Arrays.copyOfRange(b,from,p);}
        byte[] optionalBlob(){int from=p;if(bool()==0)blob();return Arrays.copyOfRange(b,from,p);}
        void end(){if(left()!=0)throw new Bad("trailing");}
    }
    private static final class Out extends ByteArrayOutputStream{
        Out u8(int v){write(v);return this;}
        Out i32(int v){write(v>>>24);write(v>>>16);write(v>>>8);write(v);return this;}
        Out le(int v,int n){for(int i=0;i<n;i++)write(v>>>8*i);return this;}
        Out put(byte[] v){write(v,0,v.length);return this;}
        Out varint(int v){while(v>127||v<0){write(v&127|128);v>>>=7;}write(v);return this;}
    }
}
