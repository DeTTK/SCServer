package szserver.net;

import com.google.gson.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import szserver.inventory.ItemStack;

/**
 * Letters with attachments and auction lots, saved in {@code <data>/post.json}. Items are stored whole (ItemStack.json).
 * Used by the network owner only. Packets: {@link MailPackets}. Auction: bid step 2 % (at most 35,000), fee 5 %, 25 lots.
 */
final class PostOffice {
    static final int GRID=MailPackets.GRID_SLOTS,MAX_LETTERS=500,MAX_LOTS=25,PAGE=50;
    static final class Letter{int id;UUID to,from;String toName="",fromName="",topic="",text="";long money,sent;List<ItemStack> items=List.of();int status,category;boolean hiddenIn,hiddenOut;
        boolean attached(){return money>0||!items.isEmpty();}}
    static final class Lot{int id;UUID uuid,owner,bidder;String ownerName="",bidderName="",category="";ItemStack item;long start,buyout,started,ends,current;}

    private final Path file;private final TreeMap<Integer,Letter> letters=new TreeMap<>();private final TreeMap<Integer,Lot> lots=new TreeMap<>();private final Map<UUID,String> people=new LinkedHashMap<>();
    private int next=1;private boolean dirty;private long savedAt;String error="";long sent,taken,sold;

    PostOffice(Path file){
        this.file=file.toAbsolutePath();if(!Files.exists(this.file))return;
        try{
            var o=JsonParser.parseString(Files.readString(this.file,StandardCharsets.UTF_8)).getAsJsonObject();next=o.get("next").getAsInt();
            for(var e:o.getAsJsonObject("people").entrySet())people.put(UUID.fromString(e.getKey()),e.getValue().getAsString());
            for(var e:o.getAsJsonArray("letters")){var l=letter(e.getAsJsonObject());letters.put(l.id,l);}
            for(var e:o.getAsJsonArray("lots")){var l=lot(e.getAsJsonObject());lots.put(l.id,l);}
        }catch(RuntimeException|IOException bad){ // keep the unreadable file
            error="post.json: "+bad.getMessage();letters.clear();lots.clear();people.clear();
            try{Files.copy(this.file,this.file.resolveSibling("post.json.broken-"+System.currentTimeMillis()));}catch(IOException ignored){}
        }
    }
    private static String text(JsonObject o,String k){return o.has(k)?o.get(k).getAsString():"";}
    private static UUID uuid(JsonObject o,String k){return o.has(k)?UUID.fromString(o.get(k).getAsString()):null;}
    private static Letter letter(JsonObject o){
        var l=new Letter();l.id=o.get("id").getAsInt();l.to=uuid(o,"to");l.from=uuid(o,"from");l.toName=text(o,"toName");l.fromName=text(o,"fromName");l.topic=text(o,"topic");l.text=text(o,"text");
        l.money=o.get("money").getAsLong();l.sent=o.get("sent").getAsLong();l.status=o.get("status").getAsInt();l.category=o.get("category").getAsInt();l.hiddenIn=o.has("hiddenIn");l.hiddenOut=o.has("hiddenOut");
        var items=new ArrayList<ItemStack>();for(var i:o.getAsJsonArray("items"))items.add(ItemStack.read(i.getAsJsonObject()));l.items=List.copyOf(items);return l;
    }
    private static Lot lot(JsonObject o){
        var l=new Lot();l.id=o.get("id").getAsInt();l.uuid=uuid(o,"uuid");l.owner=uuid(o,"owner");l.bidder=uuid(o,"bidder");l.ownerName=text(o,"ownerName");l.bidderName=text(o,"bidderName");l.category=text(o,"category");l.item=ItemStack.read(o.getAsJsonObject("item"));
        l.start=o.get("start").getAsLong();l.buyout=o.get("buyout").getAsLong();l.started=o.get("started").getAsLong();l.ends=o.get("ends").getAsLong();l.current=o.get("current").getAsLong();return l;
    }
    private static void put(JsonObject o,String k,UUID v){if(v!=null)o.addProperty(k,v.toString());}
    private void save(){
        var o=new JsonObject();o.addProperty("next",next);var names=new JsonObject();people.forEach((id,name)->names.addProperty(id.toString(),name));o.add("people",names);
        var list=new JsonArray();
        for(var l:letters.values()){var j=new JsonObject();j.addProperty("id",l.id);put(j,"to",l.to);put(j,"from",l.from);j.addProperty("toName",l.toName);j.addProperty("fromName",l.fromName);j.addProperty("topic",l.topic);j.addProperty("text",l.text);j.addProperty("money",l.money);
            j.addProperty("sent",l.sent);j.addProperty("status",l.status);j.addProperty("category",l.category);if(l.hiddenIn)j.addProperty("hiddenIn",true);if(l.hiddenOut)j.addProperty("hiddenOut",true);var items=new JsonArray();for(var i:l.items)items.add(i.json());j.add("items",items);list.add(j);}
        o.add("letters",list);var open=new JsonArray();
        for(var l:lots.values()){var j=new JsonObject();j.addProperty("id",l.id);put(j,"uuid",l.uuid);put(j,"owner",l.owner);put(j,"bidder",l.bidder);j.addProperty("ownerName",l.ownerName);j.addProperty("bidderName",l.bidderName);j.addProperty("category",l.category);j.add("item",l.item.json());
            j.addProperty("start",l.start);j.addProperty("buyout",l.buyout);j.addProperty("started",l.started);j.addProperty("ends",l.ends);j.addProperty("current",l.current);open.add(j);}
        o.add("lots",open);
        try{Files.createDirectories(file.getParent());Path next=file.resolveSibling(file.getFileName()+".tmp");Files.writeString(next,o.toString(),StandardCharsets.UTF_8);Files.move(next,file,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);dirty=false;savedAt=System.currentTimeMillis();}
        catch(IOException bad){dirty=true;error="save: "+bad.getMessage();}
    }
    void close(){if(dirty)save();}

    // people
    void seen(UUID id,String name){if(!name.equals(people.put(id,name)))dirty=true;}
    /** Known characters by name, case ignored. */
    Map.Entry<UUID,String> person(String name){for(var e:people.entrySet())if(e.getValue().equalsIgnoreCase(name.trim()))return e;return null;}

    // letters
    private boolean in(Letter l,UUID me,int direction,int category){return (direction==MailPackets.INBOX?me.equals(l.to)&&!l.hiddenIn:me.equals(l.from)&&!l.hiddenOut)&&(category<0||l.category==category);}
    int unread(UUID me){int n=0;for(var l:letters.values())if(in(l,me,MailPackets.INBOX,-1)&&l.status==MailPackets.UNREAD)n++;return n;}
    /** Newest first. */
    byte[] page(UUID me,MailPackets.Query q){
        var out=new ArrayList<MailPackets.Message>();int total=0;
        for(var l:letters.descendingMap().values()){if(!in(l,me,q.direction(),q.category()))continue;if(total++<q.offset()||out.size()>=Math.min(PAGE,q.limit()))continue;
            out.add(new MailPackets.Message(l.id,MailPackets.Text.of(l.topic),MailPackets.Text.of(l.text),l.fromName,l.toName,attachment(l),q.direction()==MailPackets.OUTBOX?MailPackets.SENT_STATUS:l.status,"",l.sent));}
        return MailPackets.messages(out,total);
    }
    private static String attachment(Letter l){
        var items=new ArrayList<MailPackets.Item>();for(var i:l.items)items.add(new MailPackets.Item(i.id(),i.count(),null));
        return MailPackets.attachment(l.money>0?Map.of("money",l.money):Map.of(),items,"inventory");
    }
    void read(UUID me,int id){var l=letters.get(id);if(l!=null&&me.equals(l.to)&&l.status==MailPackets.UNREAD){l.status=MailPackets.READ;dirty=true;}}
    /** Letters with an attachment that was not taken are kept. */
    int delete(UUID me,MailPackets.Delete d){
        int n=0;for(var l:List.copyOf(letters.values())){
            if(!in(l,me,d.direction(),d.category())||!(d.allRead()?d.direction()==MailPackets.OUTBOX||l.status!=MailPackets.UNREAD:d.ids().contains(l.id)))continue;
            if(d.direction()==MailPackets.INBOX){if(l.attached()&&l.status!=MailPackets.TAKEN)continue;l.hiddenIn=true;}else l.hiddenOut=true;n++;drop(l);}
        if(n>0)dirty=true;return n;
    }
    private void drop(Letter l){if(l.hiddenIn&&(l.hiddenOut||l.from==null))letters.remove(l.id);}
    /** The attachment, saved as taken first; null = no such letter or already taken. */
    Letter take(UUID me,int id){var l=letters.get(id);if(l==null||!me.equals(l.to)||l.hiddenIn||!l.attached()||l.status==MailPackets.TAKEN)return null;l.status=MailPackets.TAKEN;taken++;save();return l;}
    void untake(Letter l){l.status=MailPackets.READ;taken--;save();}
    /** from null = system. */
    Letter send(UUID from,String fromName,UUID to,String toName,int category,String topic,String text,long money,List<ItemStack> items,long now){
        var l=new Letter();l.id=next++;l.from=from;l.fromName=fromName;l.to=to;l.toName=toName;l.category=category;l.topic=topic;l.text=text;l.money=money;l.items=List.copyOf(items);l.sent=now;letters.put(l.id,l);sent++;
        int kept=0;for(var old:List.copyOf(letters.descendingMap().values()))if(to.equals(old.to)&&++kept>MAX_LETTERS&&(!old.attached()||old.status==MailPackets.TAKEN)&&old.status!=MailPackets.UNREAD)letters.remove(old.id);
        save();return l;
    }

    // auction
    static long step(long price){return Math.max(1,Math.min(35_000,Math.round(price*.02)));}
    static long minimum(Lot l){return l.bidder==null?Math.max(1,l.start):l.current+step(l.current);}
    int lotsOf(UUID me){int n=0;for(var l:lots.values())if(l.owner.equals(me))n++;return n;}
    Lot lot(int id){return lots.get(id);}
    Lot place(UUID owner,String name,ItemStack item,String category,long start,long buyout,int hours,long now){
        if(start==0&&buyout==0||buyout>0&&buyout<start||start<0)throw new IllegalArgumentException("lot_price");
        var l=new Lot();l.id=next++;l.uuid=UUID.randomUUID();l.owner=owner;l.ownerName=name;l.item=item;l.category=category;l.start=start;l.buyout=buyout;l.started=now;l.ends=now+hours*3_600_000L;lots.put(l.id,l);save();return l;
    }
    /** Sends the item back to the owner. null = not the owner's lot, or it has a bid. */
    Letter cancel(UUID me,int id,long now){var l=lots.get(id);if(l==null||!l.owner.equals(me)||l.bidder!=null)return null;lots.remove(id);return send(null,"",l.owner,l.ownerName,MailPackets.AUCTION,"Лот снят","Лот снят с аукциона, предмет возвращён.",0,List.of(l.item),now);}
    /** The bidder has already paid. Returns the letters sent: refund of the previous bidder and, at the buyout price, item and money. */
    List<Letter> bid(UUID me,String name,Lot l,long price,long now){
        var out=new ArrayList<Letter>();if(l.bidder!=null)out.add(send(null,"",l.bidder,l.bidderName,MailPackets.AUCTION,"Ставка перебита","Вашу ставку перебили, деньги возвращены.",l.current,List.of(),now));
        l.bidder=me;l.bidderName=name;l.current=price;if(l.buyout>0&&price>=l.buyout)out.addAll(finish(l,now));else{if(l.ends-now<60_000)l.ends=now+60_000;save();}return out;
    }
    private List<Letter> finish(Lot l,long now){
        lots.remove(l.id);var out=new ArrayList<Letter>();
        if(l.bidder==null)out.add(send(null,"",l.owner,l.ownerName,MailPackets.AUCTION,"Лот не продан","Время вышло, покупателя не нашлось. Предмет возвращён.",0,List.of(l.item),now));
        else{sold++;out.add(send(null,"",l.bidder,l.bidderName,MailPackets.AUCTION,"Лот выигран","Предмет с аукциона.",0,List.of(l.item),now));out.add(send(null,"",l.owner,l.ownerName,MailPackets.AUCTION,"Лот продан","Продано за "+l.current+" ₽, комиссия 5 %.",l.current-l.current/20,List.of(),now));}
        return out;
    }
    byte[] lots(UUID me,MailPackets.LotQuery q){
        var ids=new HashSet<Integer>();for(var t:q.search())ids.addAll(t.ids());var found=new ArrayList<Lot>();
        for(var l:lots.values()){if(q.type()==MailPackets.LOTS_MINE&&!l.owner.equals(me)||q.type()==MailPackets.LOTS_MY_BIDS&&!me.equals(l.bidder)||!ids.isEmpty()&&!ids.contains(l.item.id())||q.onlyBuyout()&&l.buyout<=0)continue;found.add(l);}
        Comparator<Lot> order=switch(q.sort()){case 1->Comparator.comparingLong(l->l.ends);case 2->Comparator.comparingLong(l->l.bidder==null?l.start:l.current);case 3->Comparator.comparingLong(l->l.buyout);default->Comparator.comparingInt(l->l.item.id());};
        found.sort((q.descending()?order.reversed():order).thenComparingInt(l->l.id));var page=new ArrayList<MailPackets.Lot>();
        for(int i=Math.max(0,q.offset());i<found.size()&&page.size()<PAGE;i++){var l=found.get(i);
            page.add(new MailPackets.Lot(l.id,l.owner,l.ownerName,l.category,l.item.id(),"","{\"id\":"+l.item.id()+",\"stackSize\":"+l.item.count()+",\"itemDamage\":0}","",l.start,step(l.bidder==null?l.start:l.current),l.buyout,l.started,l.ends,l.bidder,l.bidderName,l.bidder==null?0:l.current,l.uuid));}
        return MailPackets.lots(page,found.size());
    }
    /** Ends expired lots and saves; returns the letters sent. */
    List<Letter> tick(long now){
        var out=new ArrayList<Letter>();for(var l:List.copyOf(lots.values()))if(l.ends<=now)out.addAll(finish(l,now));
        if(dirty&&now-savedAt>5_000)save();return out;
    }
    Map<String,Object> status(){return Map.of("letters",letters.size(),"lots",lots.size(),"people",people.size(),"sent",sent,"taken",taken,"sold",sold,"error",error);}
}
