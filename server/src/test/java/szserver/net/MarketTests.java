package szserver.net;

import com.google.gson.JsonObject;
import szserver.inventory.*;
import szserver.persistence.Journal;
import szserver.world.ResidentChunks;
import szserver.world.ResidentPlayerPages;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;

public final class MarketTests {
    private static final UUID A = new UUID(0,1), B = new UUID(0,2);
    private static int checks;
    private static void check(boolean ok,String name){if(!ok)throw new AssertionError(name);checks++;}
    private static Journal.SnapshotReader encode(InventoryJournal.PlayerSnapshot cut) throws Exception {
        var pages = new ResidentPlayerPages("inventory");
        long rev = 1+cut.revision();
        var delta = pages.encode(rev,cut.rows(),Set.of());
        var data = new HashMap<String, ResidentChunks.Saved>();
        var index = new HashMap<String, Long>();
        for (var file : delta.files()) {
            data.put(file.name(), new ResidentChunks.Saved(rev,file.bytes()));
            index.put(file.name(), rev);
        }
        return pages.reader(new ResidentChunks.StateFiles() {
            public ResidentChunks.StateIndex index() {return new ResidentChunks.StateIndex(rev,index);}
            public ResidentChunks.Saved load(String name) {return data.get(name);}
        });
    }

    private static final class State {
        final Economy economy;
        final PostOffice post;
        final MarketSettlement market;
        final AtomicLong persisted = new AtomicLong();
        final AtomicInteger attempts = new AtomicInteger(), warnings = new AtomicInteger();
        final CompletableFuture<Void> stale = new CompletableFuture<>();
        State(Path root,InventoryJournal journal) throws Exception {
            var rows = journal.marketState().get();
            economy = new Economy(root);
            economy.restore(root.resolve("economy.json"),rows);
            post = new PostOffice(root.resolve("post.json"),rows);
            var contracts = new Contracts(root.resolve("contracts.json"),root.resolve("contracts-state.json"));
            contracts.restore(rows);
            market = new MarketSettlement(journal,economy,post,contracts,persisted::get,
                () -> switch (attempts.incrementAndGet()) {
                    case 1 -> stale;
                    case 2 -> CompletableFuture.failedFuture(new java.io.IOException("test disk full"));
                    default -> {persisted.set(journal.memoryRevision()); yield CompletableFuture.completedFuture(null);}
                }, msg -> warnings.incrementAndGet());
            market.finish();
        }
    }

    private static void recovery(Path path, ItemCatalog catalog) throws Exception {
        var legacy = path.resolve("legacy.sjournal");
        var item = new ItemStack(1,9,0,new byte[]{3,1,2});
        InventoryJournal.PlayerSnapshot before, sent, taken;
        var successes = new AtomicInteger();
        int id;
        try (var journal=InventoryJournal.resident(legacy,catalog,null)) {
            var x = new State(path,journal);
            x.economy.set(A,5000);
            x.economy.set(B,0);
            x.market.finish();
            journal.commit(A,journal.load(A).give(item)).get();
            before=journal.capture().get();
            var remove=TradePlans.remove(journal.load(A),Map.of(1,9),i->true);
            var letter=new PostOffice.Letter[1];
            x.market.commit(A,remove,()->{
                check(x.economy.spend(A,1000),"withdraw");
                letter[0]=x.post.send(A,"A",B,"B",MailPackets.FROM_PLAYERS,"subject","mail",1000,List.of(item),1);
            }).get();
            id = letter[0].id;
            x.market.confirm(successes::incrementAndGet);
            sent=journal.capture().get();
            long now=System.nanoTime()+TimeUnit.SECONDS.toNanos(1);
            x.market.advance(now);
            check(x.attempts.get()==1&&successes.get()==0,"no early sent");
            x.persisted.set(before.revision());
            x.stale.complete(null);
            x.market.advance(now+=TimeUnit.SECONDS.toNanos(1));
            x.market.advance(now+=TimeUnit.SECONDS.toNanos(1));
            check(!x.market.available()&&x.warnings.get()==1&&successes.get()==0,"stale save and disk failure cannot acknowledge");
            x.market.advance(now+=TimeUnit.SECONDS.toNanos(4));
            x.market.advance(now+=TimeUnit.SECONDS.toNanos(1));
            x.market.advance(now);
            check(x.market.available()&&successes.get()==1&&x.attempts.get()==3,"confirmed once on retry");
            Map<Inventory.Address,ItemStack> full=new HashMap<>();
            for(int i=0;i<StorageLayout.BAG;i++)full.put(new Inventory.Address(1,0,i),item.count(64));
            var packed=Inventory.restore(catalog,full,1);
            try {GameInventory.receiveAll(packed,letter[0].items);throw new AssertionError("overflow");}
            catch(IllegalArgumentException expected){check(x.post.available(B,id)!=null,"no debit for a full backpack");}
            var plan=GameInventory.receiveAll(journal.load(B),letter[0].items);
            x.market.commit(B,plan,()->x.economy.earn(B,x.post.take(B,id).money)).get();
            check(x.post.take(B,id)==null,"no duplicate");
            taken=journal.capture().get();
        }
        // Encode old frozen cuts only after later changes. They must not see the mutable projection.
        for (var cut : List.of(before,sent,taken)) try(var replay=InventoryJournal.resident(legacy,catalog,encode(cut))) {
            var restored = new State(path,replay);
            check(restored.economy.balance(A)==(cut==before?5000:4000),"sender after restart");
            check(restored.economy.balance(B)==(cut==taken?1000:0),"receiver after restart");
            var pending = restored.post.available(B,id);
            check((pending!=null)==(cut==sent),"attachment state and cash at same cut");
            var all = new ArrayList<ItemStack>(replay.load(A).items().values());
            all.addAll(replay.load(B).items().values());
            if(pending!=null)all.addAll(pending.items);
            check(all.size()==1&&all.get(0).json().equals(item.json()),"one copy and exact NBT");
        }
    }
    private static void largeMail(Path path,ItemCatalog catalog) throws Exception {
        var items=new ArrayList<ItemStack>();
        var random=new Random(4);
        for(int i=0;i<40;i++){var bytes=new byte[8191];random.nextBytes(bytes);items.add(new ItemStack(1,1,0,bytes));}
        var legacy=path.resolve("large.sjournal");
        int id;
        try (var journal=new InventoryJournal(legacy,catalog)){
            var x=new State(path,journal);
            id=x.post.send(A,"A",B,"B",MailPackets.FROM_PLAYERS,"","",0,items,10).id;
            x.market.finish();
        }
        try (var journal=new InventoryJournal(legacy,catalog)) {
            var x=new State(path,journal);
            check(x.post.available(B,id).items.size()==40,"large standalone transaction");
            journal.compact().get();
        }
        InventoryJournal.PlayerSnapshot frozen;
        try (var journal=InventoryJournal.resident(legacy,catalog,null)) {
            var x=new State(path,journal);
            check(x.post.available(B,id).items.size()==40,"migration from compacted save");
            frozen=journal.capture().get();
        }
        try (var journal=InventoryJournal.resident(legacy,catalog,encode(frozen))) {
            var x=new State(path,journal);
            var contents=x.post.available(B,id).items;
            for (int i=0;i<40;i++)check(contents.get(i).json().equals(items.get(i).json()),"bounded attachment "+i);
        }
    }

    private static Contracts.Def order(String id,String item,int n){
        return new Contracts.Def(id,id,id,"fetch",item,n,100,List.of("shop"),"",null);
    }
    private static void plans(ItemCatalog catalog) throws Exception {
        var slot=new Inventory.Address(1,0,0);
        var other=new Inventory.Address(1,0,1);
        var extra=new Inventory.Address(1,0,2);
        var a=new ItemStack(1,42,0,new byte[]{1}); var b=new ItemStack(1,26,0,new byte[]{2});
        var inv=Inventory.restore(catalog,Map.of(slot,a,other,b,extra,new ItemStack(2,7,0,new byte[0])),1);
        var refs=List.of(new VendorCart.Ref(slot,a,42),new VendorCart.Ref(other,b,26));
        var offers=List.of(new Traders.Offer(1,60,500,"rounds"));
        var bound=new szserver.client.ClientStateAdapter.DropPolicy(false,"owner");
        var protectedLoot=new szserver.client.ClientStateAdapter.DropPolicy(false,null);
        check(!protectedLoot.allowed() && protectedLoot.canSellToNpc("owner"), "NPC consumes non-droppable loot");
        check(!bound.allowed() && !bound.canSellToNpc("other") && bound.canSellToNpc("owner"), "owner-only sale");
        var sale=TradePlans.sell(inv,refs,offers,i->protectedLoot.canSellToNpc("owner"));
        check(sale.payment()==500&&sale.plan().moved()==60&&sale.plan().after().at(other).count()==8,"pay for complete bundles, keep remainder");
        try {TradePlans.sell(inv,refs.subList(0,1),offers,i->true);throw new AssertionError("free sale");}
        catch(IllegalArgumentException expected){check(inv.at(slot)==a,"no zero payout");}
        try {TradePlans.sell(inv,refs,offers,i->i!=b);throw new AssertionError("personal");}
        catch(IllegalArgumentException expected){check(expected.getMessage().equals("personal_item"),"personal rejected");}
        var replaced=inv.replace(Map.of(slot,new ItemStack(1,42,0,new byte[]{3})),0).after();
        try {TradePlans.sell(replaced,refs,offers,i->true);throw new AssertionError("changed item");}
        catch(IllegalArgumentException expected){check(expected.getMessage().equals("item_changed"),"replaced slot rejected");}
        var batch=TradePlans.select(List.of(order("a","1",41),order("b","2",3),order("c","1",28),order("d","1",24)),Integer::valueOf,id->id==1?68:7);
        check(batch.orders().size()==3&&batch.required().equals(Map.of(1,65,2,3)),"one reservation per item");
        var plan=TradePlans.remove(inv,batch.required(),i->true);
        check(plan.after().revision()==2&&plan.after().at(extra).count()==4&&plan.after().at(other).count()==3,"all orders in one mutation");
        var posting=new Contracts.Posting("bar","","",false,"",Map.of("x",4,"alt",5),List.of(),"","",0);
        var board=new Contracts.Def("f","","","fetch","1",41,50,List.of("board:bar"),"",posting);
        check(TradePlans.reward(board,key->2).equals(Map.of(2,9)),"aliases share the same reward stack");
        try {TradePlans.reward(board,key->key.equals("x")?2:null);throw new AssertionError("partial reward");}
        catch(IllegalArgumentException expected){check(inv.at(slot)==a,"failed reward keeps original items");}
        var first=new Contracts.Active("f","board:bar","",0,10);
        var second=new Contracts.Active("f","board:bar","",0,11);
        check(TradePlans.unchanged(List.of(first),List.of(first),board),"active acceptance");
        check(!TradePlans.unchanged(List.of(first),List.of(second),board),"stale board operation");
        check(!TradePlans.unchanged(List.of(first),List.of(),board),"cancelled board operation");
        var full=new HashMap<Inventory.Address,ItemStack>();
        for(int i=0;i<StorageLayout.BAG-1;i++)full.put(new Inventory.Address(1,0,i),a.count(64));
        var almost=Inventory.restore(catalog,full,1);
        var all=new HashMap<>(full);
        all.put(new Inventory.Address(1,0,StorageLayout.BAG-1),b.count(64));
        var filled=Inventory.restore(catalog,all,7);
        var prize=new ItemStack(2,1,0,new byte[]{3});
        var swapped=TradePlans.exchange(filled,Map.of(1,64),List.of(prize),i->true);
        check(swapped.after().revision()==8 && swapped.after().items().size()==StorageLayout.BAG
            && swapped.after().items().values().stream().anyMatch(i->i.id()==2),"barter reuses vacated slot in one revision");
        var last=new Inventory.Address(1,0,StorageLayout.BAG-1);
        check(TradePlans.exchange(filled,Map.of(1,64),List.of(prize),i->true,List.of(last)).after().at(slot).count()==64,"barter takes what lies in its slots first");
        try {TradePlans.exchange(filled,Map.of(1,63),List.of(prize),i->true);throw new AssertionError("overflow barter");}
        catch(IllegalArgumentException expected){check(filled.at(slot).count()==64 && filled.revision()==7,"failed barter consumes nothing");}
        try {TradePlans.exchange(filled,Map.of(1,64),List.of(prize),i->false);throw new AssertionError("wrong owner");}
        catch(IllegalArgumentException expected){check(filled.at(slot).count()==64,"barter honors owner");}
        try {GameInventory.receiveAll(almost,List.of(b.count(64),a));throw new AssertionError("partial basket");}
        catch(IllegalArgumentException expected){check(almost.items().size()==StorageLayout.BAG-1,"cart all or nothing");}
    }

    public static void main(String[] args) throws Exception {
        var root=Files.createTempDirectory(Path.of(args[0]),"market-");
        Path file=root.resolve("items.json");
        Files.writeString(file,"{\"1\":{\"type\":\"medicine\"},\"2\":{\"type\":\"medicine\"}}");
        var catalog=TestCatalog.current(file);
        plans(catalog);
        recovery(root,catalog);
        try(var journal = InventoryJournal.resident(root.resolve("barter.sjournal"),catalog,null)) {
            var state=new State(root.resolve("barter"),journal);
            var input=new ItemStack(1,3,0,new byte[]{1});
            journal.commit(A,journal.load(A).give(input)).get();
            var swap=TradePlans.exchange(journal.load(A),Map.of(1,3),List.of(new ItemStack(2,1,0,new byte[]{4})),i->true);
            state.market.commit(A,swap,()->{}).get();
            check(journal.load(A).items().values().iterator().next().id()==2,"item-only barter persists without wallet changes");
        }
        var cart=new VendorCart(true);
        check(cart.slot(new Inventory.Address(1,3,0)) && !cart.slot(new Inventory.Address(1,0,3)) && !cart.slot(new Inventory.Address(0,3,0)),"every barter slot is a container");
        check(new VendorCart(false).slot(new Inventory.Address(1,0,3)) && !new VendorCart(false).slot(new Inventory.Address(1,3,0)),"the sell cart is one container");
        check(Traders.BARTER_CURRENCIES.get("sleeves")==389 && RustEntities.attributeId(389)==407 && RustEntities.attributeId(387)==405,"casings attribute");
        largeMail(root,catalog);
        var bad=root.resolve("economy.json");
        Files.writeString(bad,"{broken");
        try {new Economy(root).restore(bad,Map.of());throw new AssertionError("damaged balance accepted");}
        catch(IllegalStateException expected){check(Files.readString(bad).equals("{broken"),"damaged file retained");}
        try(var files=Files.list(root)){
            var copy=files.filter(p->p.getFileName().toString().startsWith("economy.json.broken-")).findFirst().orElseThrow();
            check(Files.readString(copy).equals("{broken"),"exact backup");
        }
        System.out.println("MarketTests: "+checks+" checks passed");
    }
}
