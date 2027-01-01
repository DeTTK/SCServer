package szserver.net;

import java.io.DataInputStream;
import java.io.DataOutput;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import szserver.inventory.ItemStack;

/**
 * Bodies of the New Year screens: tree, snowman, lottery, calendar. The numbers and classes are those of the kit.
 * Rust: where its body is different the method has a flag "rust" and writes the Rust body itself. RustRpc then only changes the
 * type number and RustOutgoing passes the plain packets on. All other bodies are the same for both clients.
 * Nullable values start with a byte: 0 = value follows, 1 = absent.
 */
final class NewYearPackets {
    /** Client to server, kit numbers. The server reads the body of ATTACH only; the others are signals. */
    static final int ATTACH=307,VIEW_CLOSED=2025,MAP_DONE=1301,RECAP_SEEN=1235;
    // requests to the game server (packet 466) and their answers (packet 921)
    static final int OWN_TREE=4,R_OWN_TREE=51,INVEST=96,R_INVEST=58,EQUIP=35,R_EQUIP=11,FEED=70,R_FEED=80,MAP=34,R_MAP=67,
        OPEN_TILE=17,R_OPEN_TILE=102,CALENDAR=87,R_CALENDAR=4,CLAIM_DAY=89,R_CLAIM_DAY=47,CLAIM_WEEK=45,R_CLAIM_WEEK=46,GRANT_CASES=56,R_GRANT_CASES=44;
    // backend requests (packet 785) and their answers (packet 1524)
    static final int CB_TREE=37,R_TREE=14,CB_FRIENDS=51,R_FRIENDS=59,CB_GRANTS_TOTAL=68,R_GRANTS_TOTAL=7,CB_GRANTS_BOARD=69,R_GRANTS_BOARD=72,
        CB_BOARD=60,R_BOARD=85,CB_PROFILE=10,R_PROFILE=87,CB_POSITION=100,R_POSITION=66,CB_PLAYERS=95,R_PLAYERS=83;
    // server to client, kit classes
    static final String CF_REPLY="977073877",CB_REPLY="811671987",SELF_SYNC="604318053",LEVEL_REWARD="524936032",SET_REWARD="559565137",CALENDAR_REWARD="1102044326";
    // player attributes: i32, i32, i32, i16
    static final int A_MAX_LEVEL=161,A_MAP_NORMAL=162,A_MAP_TURBO=163,A_MAP_MODE=164;

    static final int SLOTS=14;
    /** Order = number on the wire and in the attribute "selected map". */
    enum Mode {NORMAL,TURBO}
    /** Things unlocked by a tree level (Rust popup only). */
    static final int U_SNOWMAN=0,U_RUDOLF=1,U_CASE_SHOP=2;

    /** invested: toy item -> number of toys put into it. waiting: toy item -> toys not merged yet; the client merges them at once. */
    record Toys(Map<Integer,Integer> invested,Map<Integer,Integer> waiting){}
    /** Four counters of the postcard tab. */
    record Grants(int toSend,int toOpen,int sent,int received){static final Grants NONE=new Grants(0,0,0,0);}
    /** slots: item per place, 0 = empty. settlement: base whose scene is drawn. best and bonus are shown by the Rust client only. */
    record Tree(int[] slots,Toys toys,Collection<String> sets,int snowman,int best,int bonus,List<ItemStack> mapProgress,String settlement,Grants grants){}
    /** item null = closed. kind: 0 fill, 1 red, 2 yellow. around: highest kind among the four neighbours. */
    record Tile(int x,int y,ItemStack item,int kind,int around){}
    record Day(int index,int treeLevel){}
    /** days: opened days, counted from 0 at the start date. weeks: taken week gifts, from 0. drops: ids of the bonus drops already won. */
    record Calendar(List<Day> days,Collection<Integer> weeks,Collection<String> drops){}
    /** toys: 28 numbers {item, invested} x 14. score, best, bonus are for the Rust client. */
    record Player(int place,String name,int[] toys,int snowman,int score,int best,int bonus){}
    record Grade(int place,String name,int number){}
    /** currency null = an ordinary day; otherwise the day was missed and is paid with this currency. treeLevel -1 = not sent (Rust). */
    record ClaimDay(String currency,int day,int treeLevel){}
    record OpenTile(Mode mode,int x,int y){}
    record Request(int seq,int type,DataInputStream in){}

    // ---- answers of the game server ----
    /** Opens the tree screen. scene null = the client takes its own file; the Java client cannot read the present ones. */
    static byte[] ownTree(int seq,Tree t,byte[] scene,boolean rust){return reply(seq,R_OWN_TREE,Wire.bytes(o->{
        slots(o,t.slots());toys(o,t.toys());texts(o,t.sets());o.writeInt(t.snowman());
        if(rust){o.writeInt(t.best());o.writeInt(t.bonus());}
        o.writeInt(t.mapProgress().size());for(var s:t.mapProgress())o.write(InventoryPackets.stack(s));
        o.writeUTF(t.settlement());o.writeBoolean(scene==null);if(scene!=null){o.writeInt(scene.length);o.write(scene);}
        var g=t.grants();o.writeInt(g.toSend());o.writeInt(g.toOpen());o.writeInt(g.sent());o.writeInt(g.received());
    }));}
    /** Toys after merging: waiting must be empty now. */
    static byte[] invested(int seq,Toys toys){return reply(seq,R_INVEST,Wire.bytes(o->toys(o,toys)));}
    /** The tree after "hang the whole set". slots null = nothing changed. */
    static byte[] equipped(int seq,int[] slots,Collection<String> sets){return reply(seq,R_EQUIP,Wire.bytes(o->{
        o.writeBoolean(slots==null);if(slots!=null)slots(o,slots);o.writeBoolean(sets==null);if(sets!=null)texts(o,sets);
    }));}
    static byte[] fed(int seq,int snowman){return reply(seq,R_FEED,Wire.bytes(o->o.writeInt(snowman)));}
    /** tiles: index y*width+x, all of them; closed tiles are written without item and with zeros. */
    static byte[] map(int seq,int width,int height,List<Tile> tiles){return reply(seq,R_MAP,Wire.bytes(o->{
        o.writeInt(width);o.writeInt(height);
        o.writeInt(tiles.size());for(var t:tiles)o.writeByte(t.item()==null?0:t.kind());
        o.writeInt(tiles.size());for(var t:tiles)o.writeByte(t.item()==null?0:t.around());
        o.writeInt(tiles.size());for(var t:tiles)o.write(InventoryPackets.stack(t.item()));
    }));}
    /** One tile, or all that were left when the last yellow one was opened. */
    static byte[] opened(int seq,List<Tile> tiles){return reply(seq,R_OPEN_TILE,Wire.bytes(o->{
        o.writeInt(tiles.size());for(var t:tiles){o.writeInt(t.x());o.writeInt(t.y());o.write(InventoryPackets.stack(t.item()));o.writeByte(t.kind());o.writeByte(t.around());}
    }));}
    /** type: R_CALENDAR, R_CLAIM_DAY or R_CLAIM_WEEK; all three carry the whole state. */
    static byte[] calendar(int seq,int type,Calendar c){return reply(seq,type,Wire.bytes(o->{
        o.writeInt(c.days().size());for(var d:c.days()){o.writeInt(d.index());o.writeInt(d.treeLevel());}
        o.writeInt(c.weeks().size());for(int w:c.weeks())o.writeInt(w);
        texts(o,c.drops());
    }));}
    /** Refuses to open postcard cases: {bool ok; receipt absent; rewards absent; i32 0}. */
    static byte[] noCases(int seq){return reply(seq,R_GRANT_CASES,new byte[]{0,1,1,0,0,0,0});}

    // ---- answers of the backend ----
    /** Another player's tree. score: whole points, shown by the Rust client. */
    static byte[] foreignTree(int seq,Player p,boolean friend,int sent,int received,boolean rust){return reply(seq,R_TREE,Wire.bytes(o->{
        o.writeUTF(p.name());numbers(o,p.toys());o.writeInt(p.snowman());if(rust)o.writeInt(p.score());o.writeBoolean(friend);o.writeInt(sent);o.writeInt(received);
    }));}
    static byte[] friends(int seq,List<Player> rows,boolean rust){return reply(seq,R_FRIENDS,Wire.bytes(o->{
        o.writeInt(rows.size());for(var p:rows){
            o.writeUTF(p.name());
            if(rust){o.writeInt(p.best());o.writeInt(p.bonus());o.writeInt(p.snowman());o.writeInt(p.score());o.writeInt(p.place());}
            else{numbers(o,p.toys());o.writeInt(p.snowman());o.writeInt(p.place());}
        }
    }));}
    /** own: the player's own row. updated: time in the head of the board. leagueScores: points where each league starts. nextLeague: points where the next league starts, kit only. */
    static byte[] board(int seq,List<Player> rows,Player own,int players,Instant updated,int nextLeague,int[] leagueScores,boolean rust){return reply(seq,R_BOARD,Wire.bytes(o->{
        o.writeInt(rows.size());for(var p:rows)row(o,p,rust);row(o,own,rust);
        o.writeInt(players);moment(o,updated);if(!rust)o.writeInt(nextLeague);numbers(o,leagueScores);
    }));}
    static byte[] grantsBoard(int seq,List<Grade> sent,List<Grade> received,Grade ownSent,Grade ownReceived,Instant counted,boolean rust){return reply(seq,R_GRANTS_BOARD,Wire.bytes(o->{
        grades(o,sent);grades(o,received);if(rust){o.writeInt(0);o.writeInt(0);}
        grade(o,ownSent);grade(o,ownReceived);moment(o,counted);
    }));}
    /** Line in a player's profile. place -1 = no league, the profile then shows level and carrot. level counts from 0. */
    static byte[] profile(int seq,int place,int players,int level,float carrot,int score,boolean rust){return reply(seq,R_PROFILE,Wire.bytes(o->{
        o.writeInt(place);o.writeInt(players);o.writeInt(level);o.writeFloat(carrot);if(rust)o.writeInt(score);
    }));}
    /** R_POSITION (-1 = unknown), R_PLAYERS, R_GRANTS_TOTAL. */
    static byte[] number(int seq,int type,int value){return reply(seq,type,Wire.bytes(o->o.writeInt(value)));}

    // ---- plain packets, server to client ----
    /** Own tree and snowman on the world object "newyeartree"; gifts = size of the pile under it. */
    static byte[] selfSync(int[] slots,int snowman,int gifts){return Wire.bytes(o->{numbers(o,slots);o.writeInt(snowman);o.writeInt(gifts);});}
    /**
     * Window "new tree level". Levels count from 0. unlocks: U_... numbers. The kit body has only the new level.
     * The Rust body has a list "level per reward"; left empty here, a missing entry means the new level.
     */
    static byte[] levelReward(int before,int level,Map<Integer,Integer> items,List<Integer> unlocks,boolean rust){return Wire.bytes(o->{
        if(rust)o.writeInt(before);o.writeInt(level);items(o,items);
        if(rust){o.writeInt(0);o.writeInt(unlocks.size());for(int u:unlocks)o.writeInt(u);}
    });}
    static byte[] setReward(String set,Map<Integer,Integer> items){return Wire.bytes(o->{o.writeUTF(set);items(o,items);});}
    /** index: day or week from 0; the window writes index + 1. */
    static byte[] calendarReward(int index,boolean week,Map<Integer,Integer> items){return Wire.bytes(o->{o.writeInt(index);o.writeBoolean(week);items(o,items);});}

    /** Notification that opens the tree screen with its key (Y). Link read in the Java client. */
    static byte[] invitation(long now){return Wire.dynamic("56596781",Wire.bytes(o->{
        o.writeInt(0);o.writeUTF("generic");o.writeLong(now);o.writeLong(now+60_000);o.writeByte(10);o.writeUTF("");
        text(o,"title","Ёлочка");text(o,"msg","Открыть новогоднюю ёлку.");o.writeByte(8);o.writeUTF("icon_id");o.writeUTF("gift");o.writeByte(8);o.writeUTF("link");o.writeUTF("newyear://tree");o.writeByte(0);
    }));}
    private static void text(DataOutput o,String key,String value)throws IOException{o.writeByte(10);o.writeUTF(key);o.writeByte(1);o.writeUTF("type");o.writeByte(0);o.writeByte(8);o.writeUTF("text");o.writeUTF(value);o.writeByte(0);}

    // ---- client to server ----
    /** {slot, item}; item 0 = take the toy off. */
    static int[] attach(byte[] body)throws IOException{var in=Wire.input(body);int slot=in.readInt(),item=in.readInt();if(slot<0||slot>=SLOTS)throw new IOException("tree_slot");return end(in,new int[]{slot,item});}
    /** Body of 466 and of 785. A Rust backend request has a suffix behind its fields: do not look for the end there. */
    static Request request(byte[] body)throws IOException{var in=Wire.input(body);return new Request(in.readInt(),in.readShort(),in);}
    static int[] equip(Request r)throws IOException{return end(r.in(),list(r.in(),64));}
    static Mode map(Request r)throws IOException{return end(r.in(),mode(r.in()));}
    static OpenTile openTile(Request r)throws IOException{var in=r.in();return end(in,new OpenTile(mode(in),in.readInt(),in.readInt()));}
    static ClaimDay claimDay(Request r,boolean rust)throws IOException{var in=r.in();String currency=in.readBoolean()?null:text(in,64);int day=in.readInt();return end(in,new ClaimDay(currency,day,rust?-1:in.readInt()));}
    /** CLAIM_WEEK: week from 0. */
    static int number(Request r)throws IOException{return end(r.in(),r.in().readInt());}
    /** CB_TREE, CB_PROFILE, CB_POSITION: player name. */
    static String name(Request r)throws IOException{return text(r.in(),96);}

    // ---- parts ----
    static byte[] reply(int seq,int type,byte[] body){return Wire.bytes(o->{o.writeInt(seq);o.writeShort(type);o.write(body);});}
    /** NBT {Slots: [{index, itemId}] x 14}, packed; itemId is left out when the place is empty. */
    private static void slots(DataOutput o,int[] items)throws IOException{
        byte[] raw=Wire.bytes(n->{
            n.writeByte(10);n.writeUTF("");n.writeByte(9);n.writeUTF("Slots");n.writeByte(10);n.writeInt(SLOTS);
            for(int i=0;i<SLOTS;i++){tag(n,"index",i);if(items[i]!=0)tag(n,"itemId",items[i]);n.writeByte(0);}
            n.writeByte(0);
        });
        byte[] packed=DialogPackets.gzip(raw);o.writeInt(packed.length);o.write(packed);
    }
    private static void tag(DataOutput o,String key,int value)throws IOException{o.writeByte(3);o.writeUTF(key);o.writeInt(value);}
    private static void toys(DataOutput o,Toys t)throws IOException{counts(o,t.invested());counts(o,t.waiting());}
    private static void counts(DataOutput o,Map<Integer,Integer> rows)throws IOException{Wire.varint(o,rows.size());for(var e:rows.entrySet()){o.writeInt(e.getKey());o.writeInt(e.getValue());}}
    private static void items(DataOutput o,Map<Integer,Integer> rows)throws IOException{
        var list=new ArrayList<>(rows.entrySet());
        o.writeInt(list.size());for(var e:list)o.writeInt(e.getKey());o.writeInt(list.size());for(var e:list)o.writeInt(e.getValue());
    }
    private static void row(DataOutput o,Player p,boolean rust)throws IOException{
        o.writeInt(p.place());o.writeUTF(p.name());o.writeInt(p.score());
        if(rust){o.writeInt(p.best());o.writeInt(p.bonus());}else numbers(o,p.toys());
        o.writeInt(p.snowman());
    }
    private static void grades(DataOutput o,List<Grade> rows)throws IOException{o.writeInt(rows.size());for(var g:rows)grade(o,g);}
    private static void grade(DataOutput o,Grade g)throws IOException{o.writeInt(g.place());o.writeUTF(g.name());o.writeInt(g.number());}
    private static void numbers(DataOutput o,int[] values)throws IOException{o.writeInt(values.length);for(int v:values)o.writeInt(v);}
    private static void texts(DataOutput o,Collection<String> values)throws IOException{o.writeInt(values.size());for(var v:values)o.writeUTF(v);}
    private static void moment(DataOutput o,Instant at)throws IOException{o.writeLong(at.getEpochSecond());o.writeInt(at.getNano());}
    private static Mode mode(DataInputStream in)throws IOException{int m=in.readInt();if(m<0||m>1)throw new IOException("map_mode");return Mode.values()[m];}
    private static int[] list(DataInputStream in,int limit)throws IOException{int n=in.readInt();if(n<0||n>limit)throw new IOException("list_limit");int[] out=new int[n];for(int i=0;i<n;i++)out[i]=in.readInt();return out;}
    private static String text(DataInputStream in,int limit)throws IOException{String s=in.readUTF();if(s.length()>limit)throw new IOException("text_limit");return s;}
    private static <T> T end(DataInputStream in,T value)throws IOException{if(in.available()!=0)throw new IOException("trailing_bytes");return value;}
    private NewYearPackets(){}
}
