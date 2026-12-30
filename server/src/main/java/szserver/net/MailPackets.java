package szserver.net;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Mail, storages and auction. Encoders return a kit body; RPC replies come without {i32 seq; i16 type}, see {@link #reply}.
 * Rust bodies are equal unless a rust...() converter exists.
 *
 *   S2C  272 mail received (empty)      S2C  211 attachment status     -> attachmentStatus
 *   S2C 2000 open the letter window     S2C  547 letter sent (empty)
 *   S2C  853 message box                S2C  936 open the lot window   -> window
 *   S2C  498 auction list               S2C  833 bid made
 *   S2C  669 open personal storage      S2C 1576 trash, 637 backup     -> window(-1)
 *   C2S  129 take attachment, 1174 answer a letter, 1545 auction list, 1798 cancel lot, 929 bid: bare
 *   C2S  275 mark as read, 702 send letter, 1442 place lot, CB requests (785): inside 1548 -> unwrap
 */
public final class MailPackets {
    private MailPackets(){}
    // kit classes and ids
    public static final String RECEIVED="372232846",ATTACHMENT_STATUS="918674363",OPEN_WRITE="1441614846",SENT="209721892",MESSAGE_BOX="1957097785";
    public static final String OPEN_LOT="1650807032",LOTS="1900385212",BID_MADE="1164168737",OPEN_TRASH="188043277",OPEN_BACKUP="374090357";
    public static final String CF_REPLY="977073877",CB_REPLY="811671987";
    public static final int WRAPPER=1548,CF_REQUEST=466,CB_REQUEST=785;
    public static final int TAKE=129,MARK_READ=275,SEND=702,REPLY_TO=1174,LIST_LOTS=1545,CANCEL_LOT=1798,BID=929,PLACE_LOT=1442,OPEN_TRASH_REQUEST=2060,OPEN_BACKUP_REQUEST=164;
    /** Rust ids inside the wrapper -> kit ids; bodies are equal. Profile, mail, friends and party. */
    public static final Map<Integer,Integer> RUST_WRAPPED=Map.ofEntries(Map.entry(1431,843),Map.entry(1421,536),Map.entry(1269,1037),Map.entry(1290,MARK_READ),Map.entry(2067,SEND),Map.entry(1934,PLACE_LOT),
        Map.entry(1405,FriendPackets.ADD),Map.entry(819,FriendPackets.REMOVE),Map.entry(1144,FriendPackets.ANSWER),
        Map.entry(627,NativeSocialPackets.INVITE),Map.entry(1128,NativeSocialPackets.LEAVE),Map.entry(1336,NativeSocialPackets.KICK),Map.entry(279,NativeSocialPackets.DISSOLVE),
        Map.entry(1271,NativeSocialPackets.SUGGEST),Map.entry(2051,NativeSocialPackets.JOIN),Map.entry(620,NativeSocialPackets.JOIN_ANSWER),
        Map.entry(2001,NativeSocialPackets.WAYPOINT_ADD),Map.entry(905,NativeSocialPackets.WAYPOINT_REMOVE));
    // kit RPC types; Rust numbers are in RustRpc
    public static final int CB_UNREAD=59,CB_MESSAGES=61,CB_DELETE=115,CF_CAN_USE_POSTMAN=6,CF_STORAGE_SEARCH=60;
    public static final int R_UNREAD=105,R_MESSAGES=47,R_DELETE=30,R_CAN_USE_POSTMAN=35,R_STORAGE_SEARCH=7;
    public static final int INBOX=0,OUTBOX=1;
    public static final int DAILY_REWARDS=0,AUCTION=1,FROM_PLAYERS=2,OTHER=3;
    public static final int UNREAD=0,READ=1,TAKEN=2,SENT_STATUS=3;
    public static final int TAKE_OK=0,TAKE_NO_SPACE=1,TAKE_ALREADY=2,TAKE_COURIER_NEEDED=3;
    public static final int LOTS_ALL=0,LOTS_MINE=1,LOTS_MY_BIDS=2;
    /** Attribute "pers.stor.avail" (bool, Rust 96): player is in a safe zone; enables the storage. */
    public static final int ATTR_STORAGE_AVAILABLE=95;
    /** Letter and lot window: 8 x 5, slot = y * 8 + x. */
    public static final int GRID_SLOTS=40;
    private static final int MAX=4096;

    // envelope
    /** Packet inside 1548. name = class name when it was sent by name (id 5 or 1501), else null. */
    public record Inner(int id,String name,byte[] body){}
    /** 1548 {varint id; body; bool}. Ids and names are those of the sending client. */
    public static Inner unwrap(byte[] wrapper)throws IOException{
        ByteBuffer in=ByteBuffer.wrap(wrapper);int id=Wire.varint(in);String name=null;
        if(in.remaining()<1)throw new IOException("wrapper_short");
        if(id==5||id==1501){int n=in.getShort()&65535;if(n>in.remaining()-1)throw new IOException("wrapper_name");byte[] raw=new byte[n];in.get(raw);name=new String(raw,StandardCharsets.UTF_8);}
        byte[] body=new byte[in.remaining()-1];in.get(body);return new Inner(id,name,body);
    }
    /** Request without the optional suffix; type is the client's own number. */
    public record Request(int seq,int type,DataInputStream in){}
    public static Request request(byte[] body)throws IOException{var in=Wire.input(body);return new Request(in.readInt(),in.readUnsignedShort(),in);}
    /** Kit body of 921 (CF) or 1524 (CB). For Rust use RustRpc.response; R_MESSAGES and R_STORAGE_SEARCH need their inner body converted first. */
    public static byte[] reply(int seq,int type,byte[] body){return Wire.bytes(o->{o.writeInt(seq);o.writeShort(type);o.write(body);});}

    // text component
    /** type 0 literal, 1 language key, 3 Russian + English. */
    public record Text(int type,String value,String english){
        public static Text of(String s){return new Text(0,s,null);}
        public static Text key(String key){return new Text(1,key,null);}
        public static Text both(String russian,String english){return new Text(3,russian,english);}
    }
    static void text(DataOutput o,Text t)throws IOException{
        if(t==null){o.writeByte(-1);return;}
        o.writeByte(t.type());o.writeByte(-1);
        if(t.type()==3){o.writeByte(2);o.writeUTF("ru");o.writeUTF(t.value());o.writeUTF("en");o.writeUTF(t.english());return;}
        o.writeUTF(t.value());if(t.type()==1){o.writeInt(0);o.writeInt(0);}
    }
    static void skipText(DataInputStream in)throws IOException{
        int type=in.readByte();if(type<0)return;in.readByte();
        switch(type){
            case 0->in.readUTF();
            case 1->{in.readUTF();int n=count(in);for(int i=0;i<n;i++)if(in.readBoolean())skipText(in);else in.readUTF();n=count(in);for(int i=0;i<n;i++){in.readInt();in.readUTF();}}
            case 2->{in.readInt();in.readShort();in.skipNBytes(count(in));}
            case 3->{int n=in.readUnsignedByte();if((n&128)!=0)in.readUTF();for(int i=0;i<(n&127);i++){in.readUTF();in.readUTF();}}
            default->throw new IOException("text_type");
        }
    }
    private static int count(DataInputStream in)throws IOException{int n=in.readInt();if(n<0||n>1<<20||n>in.available())throw new IOException("count");return n;}

    // mail, server -> client
    /** sender "" = system. attachment = {@link #attachment} JSON, "" = none. category is not shown anywhere. */
    public record Message(int id,Text topic,Text text,String sender,String receiver,String attachment,int status,String category,long sentMillis){}
    static void message(DataOutput o,Message m)throws IOException{
        o.writeInt(m.id());text(o,m.topic());text(o,m.text());o.writeUTF(m.sender());o.writeUTF(m.receiver());o.writeUTF(m.attachment());
        o.writeInt(m.status());o.writeUTF(m.category());instant(o,m.sentMillis());
    }
    private static void instant(DataOutput o,long millis)throws IOException{o.writeLong(Math.floorDiv(millis,1000L));o.writeInt((int)Math.floorMod(millis,1000L)*1_000_000);}
    /** Reply 47 {n messages; i32 total; bool failed}. total = size of the folder, not of this page. */
    public static byte[] messages(List<Message> page,int total){return Wire.bytes(o->{o.writeInt(page.size());for(var m:page)message(o,m);o.writeInt(total);o.writeBoolean(false);});}
    /** Rust reply 106: one more int per message (report signature). */
    public static byte[] rustMessages(byte[] kit)throws IOException{
        var in=Wire.input(kit);int n=in.readInt();if(n<0||n>MAX)throw new IOException("mail_count");
        var out=new ByteArrayOutputStream(kit.length+4*n);out.write(kit,0,4);int from=4;
        for(int i=0;i<n;i++){
            in.readInt();skipText(in);skipText(in);in.readUTF();in.readUTF();in.readUTF();in.readInt();in.readUTF();in.readLong();in.readInt();
            int to=kit.length-in.available();out.write(kit,from,to-from);out.write(new byte[4]);from=to;
        }
        if(in.available()!=5)throw new IOException("mail_tail");out.write(kit,from,5);return out.toByteArray();
    }
    /** Replies 105 (unread letters) and 30 (deleted letters). */
    public static byte[] number(int n){return Wire.bytes(o->o.writeInt(n));}
    /** Reply 35: attachments can be taken here. */
    public static byte[] flag(boolean yes){return new byte[]{(byte)(yes?1:0)};}
    /** 211: every 129 must be answered, "take selected" waits for each one. */
    public static byte[] attachmentStatus(int id,int status){return Wire.bytes(o->{o.writeInt(id);o.writeInt(status);});}
    /** 2000. receiver "" = typed by the player. Windows 41, 42 and 43 are taken. */
    public static byte[] openWrite(String receiver,int window){return Wire.bytes(o->{o.writeUTF(receiver);o.writeInt(window);});}
    /** 853: message box, or a chat line when no screen is open. title may be null. */
    public static byte[] messageBox(boolean error,Text title,Text text){return Wire.bytes(o->{o.writeInt(error?0:1);o.writeBoolean(title==null);if(title!=null)text(o,title);text(o,text);});}

    /** One attached stack; tagJson = NBT as JSON or null. */
    public record Item(int id,int count,String tagJson){}
    /** target_inventory: "inventory", "personal_storage" or "purchases_page"; read by the server only. */
    public static String attachment(Map<String,Long> currencies,List<Item> items,String target){
        if(currencies.isEmpty()&&items.isEmpty())return "";
        var b=new StringBuilder("{");
        if(!currencies.isEmpty()){b.append("\"currencies\":[");String comma="";for(var e:new TreeMap<>(currencies).entrySet()){b.append(comma).append("{\"id\":\"").append(e.getKey()).append("\",\"amount\":").append(e.getValue()).append('}');comma=",";}b.append("],");}
        if(!items.isEmpty()){b.append("\"items\":[");String comma="";for(var i:items){if(i.id()<=0||i.count()<=0)throw new IllegalArgumentException("mail_item");b.append(comma).append("{\"id\":").append(i.id()).append(",\"stackSize\":").append(i.count()).append(",\"itemDamage\":0");if(i.tagJson()!=null)b.append(",\"tag\":").append(i.tagJson());b.append('}');comma=",";}b.append("],");}
        String json=b.append("\"target_inventory\":\"").append(target).append("\"}").toString();
        if(json.getBytes(StandardCharsets.UTF_8).length>65535)throw new IllegalArgumentException("mail_attachment_size");return json;
    }

    // mail, client -> server
    /** category -1 = all. */
    public record Query(int direction,int category,int limit,int offset){}
    public static Query messagesQuery(DataInputStream in)throws IOException{
        int direction=in.readInt(),category=in.readBoolean()?-1:in.readInt();var q=new Query(direction,category,in.readInt(),in.readInt());
        if(direction<0||direction>1||category>3||q.limit()<0||q.limit()>200||q.offset()<0)throw new IOException("mail_query");return q;
    }
    /** allRead = every read letter of the folder and category, else ids. */
    public record Delete(int direction,int category,boolean allRead,List<Integer> ids){}
    public static Delete delete(DataInputStream in)throws IOException{
        int direction=in.readInt(),category=in.readBoolean()?-1:in.readInt();boolean all=in.readBoolean();return new Delete(direction,category,all,ints(in));
    }
    private static List<Integer> ints(DataInputStream in)throws IOException{int n=in.readInt();if(n<0||n>MAX)throw new IOException("list_size");var l=new ArrayList<Integer>();for(int i=0;i<n;i++)l.add(in.readInt());return l;}
    /** 129 {i32 id; UTF; bool}, 275 {i32 id}, 1798 {i32 id}. */
    public static int id(byte[] body)throws IOException{return Wire.input(body).readInt();}
    /** 1174: answer a letter; reply with 2000 and this name. */
    public static String replyTo(byte[] body)throws IOException{return Wire.input(body).readUTF();}
    /** 702. The items are in aggregate 1 of the letter window. */
    public record Letter(String text,String topic,String sender,String receiver,long roubles,String token){}
    public static Letter letter(byte[] body)throws IOException{
        var in=Wire.input(body);var l=new Letter(in.readUTF(),in.readUTF(),in.readUTF(),in.readUTF(),in.readLong(),in.readUTF());
        if(l.roubles()<0||l.text().length()>2000)throw new IOException("mail_letter");return l;
    }

    // storages
    /** 936 lot window, 1576 trash and 637 backup storage (both -1). */
    public static byte[] window(int window){return Wire.bytes(o->o.writeInt(window));}
    /** CF 60: search text and the item ids the client matched. */
    public record Search(String text,List<Integer> items){}
    public static Search search(DataInputStream in)throws IOException{String text=in.readUTF();int n=in.readInt();if(n<0||n>65536)throw new IOException("search_size");var l=new ArrayList<Integer>();for(int i=0;i<n;i++)l.add(in.readUnsignedShort());return new Search(text,l);}
    /** page 0..14, slot in the page, count. */
    public record Place(int page,int slot,int count){}
    public record Found(int item,Text name,List<Place> places){}
    /** Reply 7. */
    public static byte[] searchReply(List<Found> found){return Wire.bytes(o->{o.writeInt(found.size());for(var f:found){
        o.writeShort(f.item());o.writeShort(f.item());text(o,f.name());o.writeBoolean(true);o.writeInt(f.places().stream().mapToInt(Place::count).sum());
        o.writeInt(f.places().size());for(var p:f.places()){o.writeShort(p.slot());o.writeByte(p.page());o.writeInt(p.count());}}});}
    /** Rust reply 39: one more nullable stack after the first item id. */
    public static byte[] rustSearchReply(byte[] kit)throws IOException{
        var in=Wire.input(kit);int n=in.readInt();if(n<0||n>MAX)throw new IOException("search_count");
        return Wire.bytes(o->{o.writeInt(n);for(int i=0;i<n;i++){
            o.writeShort(in.readShort());o.writeBoolean(false);int from=kit.length-in.available();
            in.readShort();skipText(in);if(!in.readBoolean())skipText(in);in.readInt();int places=in.readInt();if(places<0||places>MAX)throw new IOException("search_places");in.skipNBytes(7L*places);
            o.write(kit,from,kit.length-in.available()-from);}});
    }

    // auction
    /** buyout 0 = none, bidder null = nobody. itemJson = item as in the mail attachment. */
    public record Lot(int id,UUID owner,String ownerName,String category,int item,String rarity,String itemJson,String additional,long start,long step,long buyout,
                      long startedMillis,long endsMillis,UUID bidder,String bidderName,long current,UUID uuid){}
    /** 498 {n lots; i32 total}, 50 per page. total -1 = the client ignores the answer. */
    public static byte[] lots(List<Lot> page,int total){return Wire.bytes(o->{o.writeInt(page.size());for(var l:page){if(l.itemJson().isEmpty())throw new IllegalArgumentException("lot_item"); // the kit client fails on a row without an item
        o.writeInt(l.id());person(o,l.owner(),l.ownerName());o.writeUTF(l.category());o.writeInt(l.item());o.writeUTF(l.rarity());o.writeUTF(l.itemJson());o.writeUTF(l.additional());
        o.writeLong(l.start());o.writeLong(l.step());o.writeLong(l.buyout());instant(o,l.startedMillis());instant(o,l.endsMillis());person(o,l.bidder(),l.bidderName());o.writeLong(l.current());uuid(o,l.uuid());}
        o.writeInt(total);});}
    private static void person(DataOutput o,UUID id,String name)throws IOException{uuid(o,id==null?new UUID(0,0):id);o.writeUTF(name==null?"":name);}
    private static void uuid(DataOutput o,UUID id)throws IOException{o.writeLong(id.getMostSignificantBits());o.writeLong(id.getLeastSignificantBits());}
    /** 833: makes the open list refresh. */
    public static byte[] bidMade(int lot,String text){return Wire.bytes(o->{o.writeInt(lot);o.writeUTF(text);});}

    public record Term(List<Integer> ids,String additional,List<String> tokens){}
    /** 1545. sort 0 item, 1 time left, 2 current price, 3 buyout; type LOTS_*; onlyBuyout is Rust only. */
    public record LotQuery(List<Term> search,String category,String rarity,int sort,boolean descending,int offset,int limit,boolean onlyBuyout,int type,List<Integer> include){}
    public static LotQuery lotQuery(byte[] body,boolean rust)throws IOException{
        var in=Wire.input(body);int n=in.readInt();if(n<0||n>MAX)throw new IOException("lot_terms");var terms=new ArrayList<Term>();
        for(int i=0;i<n;i++){var ids=ints(in);String additional=in.readBoolean()?null:in.readUTF();int m=in.readInt();if(m<0||m>MAX)throw new IOException("lot_tokens");var tokens=new ArrayList<String>();for(int k=0;k<m;k++)tokens.add(in.readUTF());terms.add(new Term(ids,additional,tokens));}
        var q=new LotQuery(terms,in.readUTF(),in.readUTF(),in.readInt(),in.readBoolean(),in.readInt(),in.readInt(),rust&&in.readBoolean(),in.readInt(),ints(in));
        if(in.available()!=0||q.type()<0||q.type()>2)throw new IOException("lot_query");return q;
    }
    /** 929. price = buyout price for "buy now". */
    public record Bid(int lot,UUID uuid,long price){}
    public static Bid bid(byte[] body)throws IOException{var in=Wire.input(body);return new Bid(in.readInt(),new UUID(in.readLong(),in.readLong()),in.readLong());}
    /** 1442 {i64 start; i64 buyout; i32 hours; UTF token}. The item is in aggregate 1 of the lot window. */
    public record LotOffer(long start,long buyout,int hours){}
    public static LotOffer placeLot(byte[] body)throws IOException{var in=Wire.input(body);var p=new LotOffer(in.readLong(),in.readLong(),in.readInt());if(p.start()<0||p.buyout()<0||!Set.of(6,12,24,48).contains(p.hours()))throw new IOException("lot_place");return p;}
}
