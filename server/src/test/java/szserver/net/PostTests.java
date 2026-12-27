package szserver.net;

import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import szserver.inventory.ItemStack;

/** Letters, attachments and auction lots. */
public final class PostTests {
    private static void check(boolean ok,String what){if(!ok)throw new AssertionError(what);}
    private static PostOffice reload(Path file, PostOffice post, Map<String, com.google.gson.JsonObject> rows) {
        var patch = new com.google.gson.JsonObject();
        post.drainChanges(patch);
        patch.entrySet().forEach(e -> {
            if (e.getValue().getAsJsonObject().isEmpty()) rows.remove(e.getKey());
            else rows.put(e.getKey(), e.getValue().getAsJsonObject());
        });
        return new PostOffice(file, rows);
    }
    public static void main(String[] args)throws Exception{
        Path file=Files.createTempDirectory("post").resolve("post.json");UUID ann=new UUID(1,1),bob=new UUID(2,2),eve=new UUID(3,3);long t=1_800_000_000_000L;
        var rows=new HashMap<String,com.google.gson.JsonObject>();var post=new PostOffice(file,rows);post.seen(ann,"Ann");post.seen(bob,"Bob");post.seen(eve,"Eve");check(post.person(" bOB ").getKey().equals(bob)&&post.person("Nobody")==null,"names");
        var gun=new ItemStack(20000,1,0,new byte[]{1,2,3},new byte[]{0});var ammo=new ItemStack(12714,90,0,new byte[0]);

        // a letter with money and two items; items survive a restart
        var l=post.send(ann,"Ann",bob,"Bob",MailPackets.FROM_PLAYERS,"","держи",500,List.of(gun,ammo),t);post=reload(file,post,rows);
        check(post.unread(bob)==1&&post.unread(ann)==0,"unread after restart");
        var inbox=Wire.input(post.page(bob,new MailPackets.Query(MailPackets.INBOX,-1,50,0)));check(inbox.readInt()==1&&inbox.readInt()==l.id,"in the inbox");
        check(ByteBuffer.wrap(post.page(ann,new MailPackets.Query(MailPackets.OUTBOX,-1,50,0))).getInt()==1&&ByteBuffer.wrap(post.page(ann,new MailPackets.Query(MailPackets.INBOX,-1,50,0))).getInt()==0,"in the outbox of the sender only");
        check(ByteBuffer.wrap(post.page(bob,new MailPackets.Query(MailPackets.INBOX,MailPackets.AUCTION,50,0))).getInt()==0,"category filter");
        post.read(ann,l.id);check(post.unread(bob)==1,"others cannot mark it");post.read(bob,l.id);check(post.unread(bob)==0,"read");
        check(post.delete(bob,new MailPackets.Delete(MailPackets.INBOX,-1,true,List.of()))==0,"a letter with things in it is not deleted");
        check(post.take(ann,l.id)==null,"only the receiver takes");var got=post.take(bob,l.id);check(got.money==500&&got.items.size()==2&&Arrays.equals(got.items.get(0).state(),new byte[]{1,2,3})&&got.items.get(1).count()==90,"things unchanged");
        check(post.take(bob,l.id)==null&&reload(file,post,rows).take(bob,l.id)==null,"taken once, also after a crash");
        check(post.delete(bob,new MailPackets.Delete(MailPackets.INBOX,-1,false,List.of(l.id)))==1&&ByteBuffer.wrap(post.page(ann,new MailPackets.Query(MailPackets.OUTBOX,-1,50,0))).getInt()==1,"deleting is per side");
        check(post.delete(ann,new MailPackets.Delete(MailPackets.OUTBOX,-1,true,List.of()))==1,"outbox emptied");

        // auction: bid, higher bid, buyout, no buyer, cancel
        check(PostOffice.step(100)==2&&PostOffice.step(1)==1&&PostOffice.step(100_000_000)==35_000,"bid step");
        try{post.place(ann,"Ann",gun,"weapon",0,0,6,t);check(false,"no price");}catch(IllegalArgumentException e){}
        var lot=post.place(ann,"Ann",gun,"weapon",100,1000,6,t);check(PostOffice.minimum(lot)==100,"start price");
        check(post.bid(bob,"Bob",lot,100,t).isEmpty()&&PostOffice.minimum(lot)==102,"first bid");
        var refund=post.bid(eve,"Eve",lot,200,t);check(refund.size()==1&&refund.get(0).to.equals(bob)&&refund.get(0).money==100,"outbid money comes back");
        check(post.cancel(ann,lot.id,t)==null,"no cancel after a bid");
        var end=post.bid(bob,"Bob",lot,1000,t);check(end.size()==3&&end.get(0).to.equals(eve)&&end.get(0).money==200&&end.get(1).to.equals(bob)&&end.get(1).items.size()==1&&end.get(2).to.equals(ann)&&end.get(2).money==950&&post.lot(lot.id)==null,"buy-out: refund, item, money without the fee");
        var idle=post.place(ann,"Ann",ammo,"bullet",10,0,6,t);check(post.tick(t+6*3_600_000L-1).isEmpty(),"still open");var back=post.tick(t+6*3_600_000L);check(back.size()==1&&back.get(0).to.equals(ann)&&back.get(0).items.get(0).count()==90&&post.lot(idle.id)==null,"no buyer: item back");
        var won=post.place(ann,"Ann",ammo,"bullet",10,0,6,t);post.bid(bob,"Bob",won,10,t);check(post.tick(t+7*3_600_000L).size()==2,"time over with a bid");
        var undo=post.place(ann,"Ann",gun,"weapon",5,0,6,t);check(post.cancel(bob,undo.id,t)==null&&post.cancel(ann,undo.id,t).items.size()==1,"owner cancels");
        post.place(ann,"Ann",gun,"weapon",100,0,6,t);post.place(bob,"Bob",ammo,"bullet",7,9,6,t);
        for(int type=0;type<3;type++){var q=new MailPackets.LotQuery(List.of(),"","",2,false,0,50,false,type,List.of());check(ByteBuffer.wrap(post.lots(ann,q)).getInt()==new int[]{2,1,0}[type],"lot list "+type);}
        check(ByteBuffer.wrap(post.lots(ann,new MailPackets.LotQuery(List.of(new MailPackets.Term(List.of(12714),null,List.of())),"","",0,false,0,50,false,0,List.of()))).getInt()==1,"search by item");

        // a damaged file is kept
        Files.writeString(file,"{broken");try{new PostOffice(file,Map.of());throw new AssertionError("corruption accepted");}catch(IllegalStateException expected){check(Files.readString(file).equals("{broken"),"preserved");}try(var dir=Files.list(file.getParent())){check(dir.anyMatch(p->p.getFileName().toString().startsWith("post.json.broken-")),"copy of the damaged file");}

        // Rust type numbers; the message list gets one more int per letter
        byte[] ask=ByteBuffer.allocate(6).putInt(9).putShort((short)21).array();var kit=ByteBuffer.wrap(RustRpc.request(true,ask));check(kit.getInt()==9&&kit.getShort()==MailPackets.CB_UNREAD&&RustRpc.emptyReply(true,ask)==null,"unread request");
        byte[] list=post.page(bob,new MailPackets.Query(MailPackets.INBOX,-1,50,0));int n=ByteBuffer.wrap(list).getInt();byte[] rust=RustRpc.response(true,MailPackets.reply(9,MailPackets.R_MESSAGES,list));
        check(n>1&&rust.length==6+list.length+4*n&&ByteBuffer.wrap(rust,4,2).getShort()==106,"letter list for Rust");
        check(ByteBuffer.wrap(RustRpc.response(false,MailPackets.reply(9,MailPackets.R_CAN_USE_POSTMAN,MailPackets.flag(true))),4,2).getShort()==74,"courier answer for Rust");
        check(ByteBuffer.wrap(RustRpc.response(false,MailPackets.reply(9,MailPackets.R_STORAGE_SEARCH,MailPackets.searchReply(List.of())))).getShort(4)==39,"storage search for Rust");

        var mail=new ServiceWindow(Services.MAIL,1,"npc");var a=new szserver.inventory.Inventory.Address(1,0,39);check(mail.id==46&&mail.slot(a)&&!mail.slot(new szserver.inventory.Inventory.Address(1,0,40)),"letter grid");
        var sale=new ServiceWindow(Services.AUCTION,1,"npc");sale.cells.put(a,new VendorCart.Ref(new szserver.inventory.Inventory.Address(1,0,0),gun,1));check(sale.id==47&&sale.slot(a)&&!sale.slot(new szserver.inventory.Inventory.Address(1,0,0)),"one thing per lot");
        System.out.println("PostTests passed");
    }
}
