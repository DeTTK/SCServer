package szserver.net;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Notice board (object doska_a1) and its contract window. Encoders return a kit body.
 *
 *   C2S 1632  use a map object               -> interact        (Rust 415)
 *   S2C  223  contract list, opens window    -> list            (Rust 190)
 *   C2S 1039  list again after a cooldown    -> requestedBoard  (Rust 248)
 *   C2S 1064  accept                         -> accept          (Rust 629, one more UTF: {@link #rustAccept})
 *   C2S 1497  refuse / cancel                -> reject          (Rust 1895)
 *   S2C 2016  active delivery in the HUD     -> active          (Rust 1775)
 *   S2C 1307  ticks until the parcel explodes -> ticksToExplode (Rust 1468)
 *   C2S  264  drop the parcel, empty         (Rust 1851)
 *
 * Nullable = byte 1 when absent, byte 0 then the value. List = i32 count.
 */
public final class ContractPackets {
    private ContractPackets(){}
    // kit classes and ids
    public static final String LIST="1415158642",ACTIVE="48340925",TICKS="1072519179";
    public static final String INTERACT_CLASS="1580860650",REQUEST_CLASS="488440205",ACCEPT_CLASS="916330713",REJECT_CLASS="1486562551",DROP_CLASS="1363542192";
    public static final int INTERACT=1632,REQUEST=1039,ACCEPT=1064,REJECT=1497,DROP=264;

    // slot status
    /** accept and refuse buttons */                                  public static final int AVAILABLE=0;
    /** disabled accept button, tooltip from Slot.cantAccept */ public static final int CANT_ACCEPT=1;
    /** taken, cannot be cancelled */                               public static final int IN_PROGRESS=2;
    /** taken, with a cancel button */                              public static final int IN_PROGRESS_REJECTABLE=3;
    /** clock until the next contract */                     public static final int ON_COOLDOWN=4;
    /** lock and Slot.reason */                                     public static final int NOT_AVAILABLE=5;
    // reward line type
    public static final int ITEM=0,MONEY=1,REPUTATION=2,PARTS=3,BATTLE_PASS_POINTS=4,CLAN_MONEY=5,CLAN_LEVEL_POINTS=6;

    // window kinds: texts are stalker/lang keys, icons are frames of atlas_contract.sheet.json
    public static final String TASKS_TITLE="contract.gui.tasks.header",TASKS_ICON="contract_icon_target";
    public static final String DELIVERY_TITLE="contract.gui.delivery.header",DELIVERY_ICON="contract_icon_backpack";
    public static final String BUTTON_ACCEPT="contract.gui.contract.accept_button.accept",BUTTON_BUY="contract.gui.contract.accept_button.buy";
    public static final Text DAILY=Text.key("contract.quest.title"),WEEKLY=Text.key("contract.quest.weekly.title");
    public static final Text NO_REPUTATION=Text.key("cnps.availability.desc.reputation"),TASK_UNAVAILABLE=Text.key("contract.quest.error.not_available");
    /** Border colours; grey is the client's default without a category. */
    public static final int GREEN=0x47D551,GREY=0x808080;
    private static final int MAX=4096;

    /** type 0 literal, 1 language key, 3 Russian + English. null = no text (i8 -1), the window then fails. */
    public record Text(int type,String value,String english){
        public static Text of(String s){return new Text(0,s,null);}
        public static Text key(String key){return new Text(1,key,null);}
        public static Text both(String russian,String english){return new Text(3,russian,english);}
    }
    /** Reward icon: numeric item id, count, damage, zstd NBT of the "tag" or null. Not the inventory stack layout. */
    public record Stack(int id,int count,int damage,byte[] nbt){
        public Stack{if(id<0||count<1)throw new IllegalArgumentException("contract_stack");}
    }
    /**
     * One reward icon. shortText = number under it, longText = tooltip. ITEM shows stack.count when min == max, else "min-max".
     * settlement and counts are read for REPUTATION only; !counts adds "will not raise your reputation".
     */
    public record Line(int type,Text shortText,Text longText,Stack stack,int min,int max,String settlement,boolean counts){
        public Line{
            if(type<0||type>CLAN_LEVEL_POINTS||shortText==null||longText==null)throw new IllegalArgumentException("contract_line");
            if(type==ITEM&&stack==null)throw new IllegalArgumentException("contract_line_item");
        }
        public static Line item(int id,int count){return new Line(ITEM,Text.of(""),Text.of(""),new Stack(id,count,0,null),0,0,null,false);}
        public static Line money(long roubles){return new Line(MONEY,Text.of(group(roubles)),Text.of(group(roubles)+" руб."),null,0,0,null,false);}
        public static Line reputation(int points,String settlement){return new Line(REPUTATION,Text.of(points+" очк."),Text.of(points+" очков репутации"),null,0,0,settlement,true);}
        public static Line parts(int n){return new Line(PARTS,Text.of(group(n)),Text.of(group(n)+" деталей для ремонта"),null,0,0,null,false);}
    }
    /** Selectable reward; index comes back in the accept packet. */
    public record Choice(int index,Line line){}
    /** One choice is drawn as a normal icon; with several, accept is locked until one is picked. */
    public record Reward(List<Choice> choices,List<Line> fixed){
        public Reward{choices=List.copyOf(choices);fixed=List.copyOf(fixed);}
        public static Reward of(Line... lines){return new Reward(List.of(),List.of(lines));}
    }
    /** label = coloured second line, title = row under the picture, description = text of the "?" button; the last two may be null. */
    public record Category(Text label,int labelColour,int borderColour,Text title,Text description){
        public static Category daily(Text title,Text description){return new Category(DAILY,GREEN,GREY,title,description);}
        public static Category weekly(Text title,Text description){return new Category(WEEKLY,GREEN,GREY,title,description);}
    }
    /** Deposit of a delivery. currency = id of currency.json, icon = "namespace:path" or null. */
    public record Cost(Text label,String currency,long amount,String icon){}
    /**
     * name = first line on the picture. position (x,y,z) or null: adds a map button and opens the map after accept.
     * picture = file name in stalker:textures/gui/contract/ without ".png", null = loading screen of the location.
     * colour = RGB of the marker (2016 only).
     */
    public record Contract(String id,Text name,Category category,Cost cost,float[] position,String location,String picture,Reward reward,int colour){}
    /**
     * id: stable UUID per board and slot, comes back in 1064 and 1497. premium slots offer premium to players without it.
     * refreshMillis (epoch, null = none): end of the cooldown; on a normal slot shown in the refuse question.
     */
    public record Slot(UUID id,int order,boolean premium,Contract contract,int status,Text reason,Long refreshMillis,Text cantAccept){
        public Slot{
            if(status<0||status>NOT_AVAILABLE)throw new IllegalArgumentException("contract_status");
            if(status<ON_COOLDOWN&&contract==null)throw new IllegalArgumentException("contract_missing");            // the client reads it without a check
            if(status==CANT_ACCEPT&&cantAccept==null)throw new IllegalArgumentException("contract_cant_accept");
            if(status==ON_COOLDOWN&&refreshMillis==null&&reason==null||status==NOT_AVAILABLE&&reason==null)throw new IllegalArgumentException("contract_reason");
        }
        public static Slot open(UUID id,int order,Contract c,long refresh){return new Slot(id,order,false,c,AVAILABLE,null,refresh,null);}
        public static Slot blocked(UUID id,int order,Contract c,long refresh,Text why){return new Slot(id,order,false,c,CANT_ACCEPT,null,refresh,why);}
        public static Slot taken(UUID id,int order,Contract c,long refresh){return new Slot(id,order,false,c,IN_PROGRESS_REJECTABLE,null,refresh,null);}
        public static Slot cooldown(UUID id,int order,long refresh){return new Slot(id,order,false,null,ON_COOLDOWN,null,refresh,null);}
        public static Slot locked(UUID id,int order,Text why){return new Slot(id,order,false,null,NOT_AVAILABLE,why,null,null);}
    }
    /** id comes back in 1039. level is 0-based, shown as level + 1. A second packet replaces only the slots. */
    public record Board(String id,Text settlement,int level,List<Slot> slots,String title,String icon,String button){
        public Board{slots=List.copyOf(slots);}
        public static Board tasks(String id,Text settlement,int level,List<Slot> slots){return new Board(id,settlement,level,slots,TASKS_TITLE,TASKS_ICON,BUTTON_ACCEPT);}
    }
    /** Display order, the client keeps the order it gets: usable first, premium first if the player has it, then order. */
    public static List<Slot> sorted(Collection<Slot> slots,boolean premium){
        return slots.stream().sorted(Comparator.<Slot>comparingInt(s->s.status()>=ON_COOLDOWN?1:0).thenComparingInt(s->s.premium()==premium?0:1).thenComparingInt(Slot::order)).toList();
    }
    /** Stable across restarts. */
    public static UUID slotId(String board,int number){return UUID.nameUUIDFromBytes(("contract-slot:"+board+":"+number).getBytes(StandardCharsets.UTF_8));}
    static String group(long n){return String.format(Locale.ROOT,"%,d",n).replace(',',' ');}

    // server -> client
    /** 223: opens the window or replaces the slots of the open one. */
    public static byte[] list(Board b){return bytes(o->{
        o.writeUTF(b.id());text(o,b.settlement());o.writeInt(b.level());
        o.writeInt(b.slots().size());for(var s:b.slots())slot(o,s);
        o.writeUTF(b.title());o.writeUTF(b.icon());o.writeUTF(b.button());
    });}
    /** 2016: title and status in the HUD quest list; with a position also a map icon and HUD marker. Only one can exist. */
    public static byte[] active(Text title,Text status,Contract contract){return bytes(o->{o.writeBoolean(false);text(o,title);text(o,status);o.writeBoolean(contract==null);if(contract!=null)contract(o,contract);});}
    public static byte[] noActive(){return new byte[]{1};}
    /** 1307, after 2016 (which resets it). 20 ticks = 1 second. The kit client does not count down, repeat it every second. */
    public static byte[] ticksToExplode(int ticks){return bytes(o->o.writeInt(ticks));}

    private static void slot(DataOutput o,Slot s)throws IOException{
        uuid(o,s.id());o.writeInt(s.order());o.writeBoolean(s.premium());
        o.writeBoolean(s.contract()==null);if(s.contract()!=null)contract(o,s.contract());
        o.writeInt(s.status());optional(o,s.reason());
        o.writeBoolean(s.refreshMillis()==null);if(s.refreshMillis()!=null){o.writeLong(Math.floorDiv(s.refreshMillis(),1000L));o.writeInt((int)Math.floorMod(s.refreshMillis(),1000L)*1_000_000);}
        optional(o,s.cantAccept());
    }
    private static void contract(DataOutput o,Contract c)throws IOException{
        o.writeUTF(c.id());text(o,c.name());
        var k=c.category();o.writeBoolean(k==null);if(k!=null){text(o,k.label());o.writeInt(k.labelColour());o.writeInt(k.borderColour());optional(o,k.title());optional(o,k.description());}
        var p=c.cost();o.writeBoolean(p==null);if(p!=null){text(o,p.label());o.writeUTF(p.currency());o.writeLong(p.amount());optional(o,p.icon());}
        float[] at=c.position();o.writeBoolean(at==null);if(at!=null){if(at.length!=3)throw new IOException("contract_position");for(float v:at)o.writeFloat(v);}
        optional(o,c.location());optional(o,c.picture());
        o.writeInt(c.reward().choices().size());for(var x:c.reward().choices()){o.writeInt(x.index());o.writeBoolean(x.line()==null);if(x.line()!=null)line(o,x.line());}
        o.writeInt(c.reward().fixed().size());for(var x:c.reward().fixed())line(o,x);
        o.writeInt(c.colour());
    }
    private static void line(DataOutput o,Line l)throws IOException{
        o.writeInt(l.type());text(o,l.shortText());text(o,l.longText());
        o.writeBoolean(l.stack()==null);if(l.stack()!=null){var s=l.stack();o.writeInt(s.id());o.writeInt(s.count());o.writeInt(s.damage());o.writeInt(s.nbt()==null?-1:s.nbt().length);if(s.nbt()!=null)o.write(s.nbt());}
        o.writeInt(l.min());o.writeInt(l.max());optional(o,l.settlement());o.writeBoolean(l.counts());
    }

    // client -> server
    /** 1632 and 1497: one UUID; for 1632 that of the map object. */
    private static UUID only(byte[] body)throws IOException{if(body.length!=16)throw new IOException("contract_uuid");var in=input(body);return new UUID(in.readLong(),in.readLong());}
    public static UUID interact(byte[] body)throws IOException{return only(body);}
    public static UUID reject(byte[] body)throws IOException{return only(body);}
    /** 1039: id of the open board. */
    public static String requestedBoard(byte[] body)throws IOException{var in=input(body);String id=in.readUTF();end(in);return id;}
    /** reward = Choice.index, 0 without choices. token: Rust only, for a contract with a cost, else "". */
    public record Accept(UUID slot,int reward,String token){}
    public static Accept accept(byte[] body,boolean rust)throws IOException{var in=input(body);var a=new Accept(new UUID(in.readLong(),in.readLong()),in.readInt(),rust?in.readUTF():"");end(in);return a;}
    /** Rust 629 -> kit 1064: first 20 bytes. */
    public static byte[] rustAccept(byte[] rust)throws IOException{accept(rust,true);return Arrays.copyOf(rust,20);}
    /** Reward lines the player gets: the picked choice, then the fixed lines. null = invalid index. */
    public static List<Line> granted(Reward r,int index){
        var real=r.choices().stream().filter(c->c.line()!=null).toList();var out=new ArrayList<Line>();
        if(!real.isEmpty()){var picked=real.stream().filter(c->c.index()==index).findFirst().orElse(null);if(picked==null)return null;out.add(picked.line());}
        out.addAll(r.fixed());return out;
    }

    private interface Body{void write(DataOutputStream o)throws IOException;}
    private static byte[] bytes(Body b){try{var out=new ByteArrayOutputStream();b.write(new DataOutputStream(out));return out.toByteArray();}catch(IOException e){throw new IllegalArgumentException(e);}}
    private static DataInputStream input(byte[] body){return new DataInputStream(new ByteArrayInputStream(body));}
    private static void end(DataInputStream in)throws IOException{if(in.available()!=0)throw new IOException("contract_trailing");}
    private static void uuid(DataOutput o,UUID v)throws IOException{o.writeLong(v.getMostSignificantBits());o.writeLong(v.getLeastSignificantBits());}
    private static void optional(DataOutput o,String s)throws IOException{o.writeBoolean(s==null);if(s!=null)o.writeUTF(s);}
    private static void optional(DataOutput o,Text t)throws IOException{o.writeBoolean(t==null);if(t!=null)text(o,t);}
    private static void text(DataOutput o,Text t)throws IOException{
        if(t==null){o.writeByte(-1);return;}
        o.writeByte(t.type());o.writeByte(-1);
        if(t.type()==3){o.writeByte(2);o.writeUTF("ru");o.writeUTF(t.value());o.writeUTF("en");o.writeUTF(t.english());return;}
        o.writeUTF(t.value());if(t.type()==1){o.writeInt(0);o.writeInt(0);}
    }

    // self-check
    /** Reads a 223 body; only the text types this class writes. */
    public static Board readList(byte[] body)throws IOException{
        var in=input(body);String id=in.readUTF();Text place=readText(in);int level=in.readInt(),n=count(in);var slots=new ArrayList<Slot>();
        for(int i=0;i<n;i++){
            UUID slot=new UUID(in.readLong(),in.readLong());int order=in.readInt();boolean premium=in.readBoolean();Contract c=in.readBoolean()?null:readContract(in);int status=in.readInt();
            Text reason=in.readBoolean()?null:readText(in);Long at=in.readBoolean()?null:Long.valueOf(in.readLong()*1000+in.readInt()/1_000_000);Text cant=in.readBoolean()?null:readText(in);
            slots.add(new Slot(slot,order,premium,c,status,reason,at,cant));
        }
        var b=new Board(id,place,level,slots,in.readUTF(),in.readUTF(),in.readUTF());end(in);return b;
    }
    private static Contract readContract(DataInputStream in)throws IOException{
        String id=in.readUTF();Text name=readText(in);
        Category k=in.readBoolean()?null:new Category(readText(in),in.readInt(),in.readInt(),in.readBoolean()?null:readText(in),in.readBoolean()?null:readText(in));
        Cost p=in.readBoolean()?null:new Cost(readText(in),in.readUTF(),in.readLong(),in.readBoolean()?null:in.readUTF());
        float[] at=in.readBoolean()?null:new float[]{in.readFloat(),in.readFloat(),in.readFloat()};
        String location=in.readBoolean()?null:in.readUTF(),picture=in.readBoolean()?null:in.readUTF();
        var choices=new ArrayList<Choice>();for(int i=count(in);i>0;i--)choices.add(new Choice(in.readInt(),in.readBoolean()?null:readLine(in)));
        var fixed=new ArrayList<Line>();for(int i=count(in);i>0;i--)fixed.add(readLine(in));
        return new Contract(id,name,k,p,at,location,picture,new Reward(choices,fixed),in.readInt());
    }
    private static Line readLine(DataInputStream in)throws IOException{
        int type=in.readInt();Text a=readText(in),b=readText(in);Stack s=null;
        if(!in.readBoolean()){int id=in.readInt(),n=in.readInt(),damage=in.readInt(),size=in.readInt();s=new Stack(id,n,damage,size<0?null:in.readNBytes(size));}
        return new Line(type,a,b,s,in.readInt(),in.readInt(),in.readBoolean()?null:in.readUTF(),in.readBoolean());
    }
    private static int count(DataInputStream in)throws IOException{int n=in.readInt();if(n<0||n>MAX)throw new IOException("contract_count");return n;}
    private static Text readText(DataInputStream in)throws IOException{
        int type=in.readByte();if(type<0)return null;in.readByte();
        if(type==3){if(in.readByte()!=2)throw new IOException("contract_text");in.readUTF();String ru=in.readUTF();in.readUTF();return new Text(3,ru,in.readUTF());}
        String v=in.readUTF();if(type==1&&(in.readInt()!=0||in.readInt()!=0)||type>1)throw new IOException("contract_text");return new Text(type,v,null);
    }

    /** Sample window for the self-check. */
    public static Board sample(long now){
        String board="supplier_quests_garage";long next=now-Math.floorMod(now,1000L)+3_600_000L;var all=new ArrayList<Slot>();
        var pick=new Reward(List.of(new Choice(0,Line.item(31006,13)),new Choice(1,Line.item(31010,11)),new Choice(2,Line.item(31012,6))),List.of(Line.money(3975),Line.reputation(10,"garage")));
        all.add(new Slot(slotId(board,0),0,true,new Contract("quest_murder_kordon_5_premium",Text.key("quest_contract.quest_murder_kordon_5_premium.name"),
            Category.daily(Text.key("quest_contract.quest_murder_kordon_5_premium.title"),Text.of("Убейте 5 военных.")),null,null,null,"contract_image_week_npc",pick,GREEN),AVAILABLE,null,next,null));
        all.add(Slot.open(slotId(board,1),1,new Contract("quest_murder_kordon_3",Text.key("quest_contract.quest_murder_kordon_3.name"),
            Category.daily(Text.key("quest_contract.quest_murder_kordon_3.title"),Text.both("Убейте 10 кабанов.","Kill 10 boars.")),null,null,null,"contract_image_week_npc",Reward.of(Line.item(31006,9),Line.money(1500),Line.reputation(8,"garage")),GREEN),next));
        var delivery=new Contract("delivery_1",Text.of("Агрокомплекс «Колос»"),new Category(Text.of("Обычный рюкзак"),0xE07830,GREY,null,null),
            new Cost(Text.key("contract.gui.delivery.deposit"),"money",2000,null),new float[]{100.5f,65f,-200.25f},"generic",null,Reward.of(new Line(ITEM,Text.of(""),Text.of(""),new Stack(31006,1,0,null),5,10,null,false)),0xE07830);
        all.add(Slot.taken(slotId(board,2),2,delivery,next));
        all.add(Slot.blocked(slotId(board,3),3,delivery,next,TASK_UNAVAILABLE));
        all.add(Slot.cooldown(slotId(board,4),4,next));
        for(int i=5;i<8;i++)all.add(Slot.locked(slotId(board,i),i,NO_REPUTATION));
        return Board.tasks(board,Text.key("settlement.id.garage.title"),0,all);
    }
    private static int checks;
    private static void check(boolean ok,String what){checks++;if(!ok)throw new AssertionError(what);}
    private static void refused(String what,Runnable r){checks++;try{r.run();}catch(IllegalArgumentException expected){return;}throw new AssertionError(what);}
    public static void main(String[] args)throws Exception{
        Board b=sample(System.currentTimeMillis());byte[] body=list(b);
        Board back=readList(body);check(Arrays.equals(list(back),body),"list round trip");check(back.slots().size()==8&&back.slots().get(1).equals(b.slots().get(1)),"slot values");
        String hex=HexFormat.of().formatHex(list(new Board("a",Text.of("b"),2,List.of(Slot.locked(new UUID(1,2),3,Text.of("c"))),"d","e","f")));
        check(hex.equals("000161"+"00ff000162"+"00000002"+"00000001"+"00000000000000010000000000000002"+"00000003"+"00"+"01"+"00000005"+"00"+"00ff000163"+"01"+"01"+"000164"+"000165"+"000166"),"list bytes "+hex);
        byte[] one=list(new Board("",Text.of(""),0,List.of(Slot.open(new UUID(0,0),0,new Contract("",Text.of(""),null,null,null,null,null,Reward.of(new Line(ITEM,Text.of(""),Text.of(""),new Stack(1,2,3,null),4,5,null,true)),0),0)),"","",""));
        check(HexFormat.of().formatHex(one).contains("00000000"+"00ff0000"+"00ff0000"+"00"+"00000001"+"00000002"+"00000003"+"ffffffff"+"00000004"+"00000005"+"01"+"01"),"line bytes");
        byte[] kit=bytes(o->{uuid(o,slotId("x",1));o.writeInt(2);}),rust=bytes(o->{o.write(kit);o.writeUTF("token");});
        check(accept(kit,false).reward()==2&&accept(kit,false).slot().equals(slotId("x",1)),"accept kit");check(accept(rust,true).token().equals("token"),"accept rust");
        check(Arrays.equals(rustAccept(rust),kit),"accept converter");boolean bad=false;try{accept(rust,false);}catch(IOException expected){bad=true;}check(bad,"accept size");
        check(reject(Arrays.copyOf(kit,16)).equals(slotId("x",1)),"reject");check(requestedBoard(bytes(o->o.writeUTF("supplier_quests_sever"))).equals("supplier_quests_sever"),"request");
        check(noActive().length==1&&ticksToExplode(100).length==4,"small bodies");var c=b.slots().get(2).contract();byte[] hud=active(Text.of("t"),Text.of("s"),c);check(hud[0]==0&&hud.length>50,"active");
        var r=b.slots().get(0).contract().reward();check(granted(r,2).get(0).stack().id()==31012&&granted(r,2).size()==3&&granted(r,7)==null,"granted");check(granted(Reward.of(Line.money(5)),0).size()==1,"granted fixed");
        check(sorted(b.slots(),false).get(0).order()==1&&sorted(b.slots(),true).get(0).order()==0&&sorted(b.slots(),true).get(7).status()==NOT_AVAILABLE,"order");
        refused("open slot without contract",()->new Slot(new UUID(0,0),0,false,null,AVAILABLE,null,null,null));refused("lock without text",()->Slot.locked(new UUID(0,0),0,null));
        refused("item line without item",()->new Line(ITEM,Text.of(""),Text.of(""),null,0,0,null,false));refused("blocked without text",()->Slot.blocked(new UUID(0,0),0,c,0,null));
        System.out.println("ContractPackets: "+checks+" checks passed, sample window "+body.length+" bytes");
    }
}
