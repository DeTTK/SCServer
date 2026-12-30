package szserver.net;

import java.nio.file.*;
import java.util.*;
import szserver.client.ItemNbt;
import szserver.inventory.*;

/** Service NPCs, mechanic and researcher windows, item condition. */
public final class ServiceTests {
    private static void check(boolean ok,String what){if(!ok)throw new AssertionError(what);}
    public static void main(String[] args)throws Exception{
        check(Overload.of(37.5f,50)==Overload.NONE&&Overload.of(37.6f,50)==Overload.LIGHT&&Overload.of(41.5f,50)==Overload.LIGHT&&Overload.of(41.7f,50)==Overload.MEDIUM&&Overload.of(46,50)==Overload.HARD&&Overload.of(50,50)==Overload.MAXIMUM&&!Overload.MAXIMUM.mayRun()&&Overload.of(70,999_999)==Overload.NONE,"overload levels");
        var tired=new StaminaRules(.1f,.05f,.02f,-.1f,0);check(Math.abs(tired.step(1,1,5,java.util.Map.of(),1,3)-.7f)<1e-5&&tired.step(.5f,1,0,java.util.Map.of(),1,5)==tired.step(.5f,1,0,java.util.Map.of(),1),"overload costs stamina, rest stays the same");
        check(!CloakRule.next(false,2,30)&&CloakRule.next(false,4,30)&&!CloakRule.next(false,4,8)&&CloakRule.next(true,4,8)&&!CloakRule.next(true,4,4.9)&&!CloakRule.next(true,.2,30),"bloodsucker out of sight");
        var rifle=new java.util.UUID(1,1);var pistol=new java.util.UUID(1,2);java.util.function.IntFunction<java.util.UUID> worn=hand->hand==6?rifle:hand==7?pistol:new java.util.UUID(0,0);
        check(HandRule.follow(rifle,5,false,worn)==6&&HandRule.follow(pistol,6,false,worn)==7&&HandRule.follow(rifle,6,false,worn)==-1&&HandRule.follow(rifle,6,true,worn)==6&&HandRule.follow(new java.util.UUID(9,9),5,false,worn)==-1,"the hand follows the gun the client reloads");
        check(HandRule.shooting(6,false,h->true)==-1&&HandRule.shooting(7,true,h->true)==7&&HandRule.shooting(5,false,h->true)==6&&HandRule.shooting(5,false,h->h==7)==7&&HandRule.shooting(5,false,h->false)==-1,"who fires holds a gun");
        for(var s:Services.values()){check(Services.of(s.id)==s,"id "+s);check(Services.role(s.id).equals(s.role)&&BaseScreens.icon(s.id).equals(s.icon)&&BaseSounds.traderGroup(s.id).equals(s.voice),"wiring "+s);check(DialogPackets.SPECIAL_ICONS.contains(s.icon),"icon "+s);check(!s.greeting().isBlank(),"greeting "+s);}
        check(Services.of("buyer_rostok")==null&&Services.role("buyer_rostok").equals("trader")&&Services.of("service_unknown")==null&&Services.of(null)==null,"real traders stay traders");
        ServicePackets.main(new String[0]);

        check(BaseScreens.faction("merc").equals("settlement_merc")&&BaseScreens.faction("csky").equals("settlement_stalkers_csky")&&BaseScreens.faction("elsewhere").equals("stalkery")&&BaseScreens.factionTitle("settlement_merc").equals("Наемник")&&BaseScreens.factionTitle("stalkery").equals("Сталкер"),"faction names of the bases");
        // every tag type survives, an empty list keeps its element type
        var tags=new LinkedHashMap<String,Object>();tags.put("b",(byte)3);tags.put("s",(short)-4);tags.put("i",70000);tags.put("l",1L<<40);tags.put("f",.25f);tags.put("d",.75);tags.put("t","имя");tags.put("a",new byte[]{1,2});tags.put("n",new int[]{5,-6});
        tags.put("list",new ArrayList<Object>(List.of(new LinkedHashMap<String,Object>(Map.of("id",16000)))));tags.put("in",new LinkedHashMap<String,Object>(Map.of("x",1)));
        byte[] raw=ItemNbt.write(tags);var back=ItemNbt.read(raw);check(Arrays.equals(ItemNbt.write(back),raw)&&back.get("d").equals(.75)&&back.get("t").equals("имя")&&((byte[])back.get("a"))[1]==2,"nbt round trip");
        byte[] empty={10,0,0,9,0,1,'q',10,0,0,0,0,0};check(Arrays.equals(ItemNbt.write(ItemNbt.read(empty)),empty),"empty list type");
        check(ItemNbt.read(new byte[0]).isEmpty()&&ItemNbt.read(new byte[]{0}).isEmpty(),"no tags");

        var item=new LinkedHashMap<String,Object>();item.put("id",(short)20000);check(ItemNbt.tagsOf(item).isEmpty(),"item without tags");item.put("tag",new LinkedHashMap<String,Object>(Map.of("ndmg",.6)));
        check(ItemCare.condition(ItemNbt.tagsOf(ItemNbt.read(ItemNbt.write(item)))).lost()==.6,"tags of a saved item");try{ItemNbt.tagsOf(new LinkedHashMap<>(Map.of("ndmg",.6)));check(false,"tags alone are not an item");}catch(java.io.IOException e){}
        // broken gear never drops below the lost maximum
        var c=ItemCare.condition(Map.of("ndmg",.1,"md_k",.3f));check(Math.abs(c.lost()-.3)<1e-6&&c.lostMaximum()==.3f,"condition follows the lost maximum");check(ItemCare.condition(Map.of()).lost()==0,"new item");
        Path config=Files.createTempDirectory("care").resolve("services.json");var care=new ItemCare(null,config);check(Files.exists(config)&&care.error.isEmpty()&&care.wear&&care.weaponPoints==1,"defaults written");
        check(Math.abs(care.armourPoints("bullet",50)-10)<1e-9&&Math.abs(care.armourPoints("bullet",500)-20)<1e-9&&Math.abs(care.armourPoints("explosion",100)-25)<1e-9&&Math.abs(care.armourPoints("electra",50)-1)<1e-9,"armour wear by kind");
        check(care.armourPoints("generic",50)==0&&care.armourPoints("ejection",50)==0&&care.armourPoints("bullet",Float.NaN)==0,"falls, emissions and nonsense do not wear armour");
        var bill=new ItemCare.Bill(100);bill.items=1;bill.price=101;try{bill.check();check(false,"too expensive");}catch(IllegalArgumentException e){check(e.getMessage().equals("not_enough_money:101"),"price in the message");}
        try{new ItemCare.Bill(5).check();check(false,"empty bill");}catch(IllegalArgumentException e){check(e.getMessage().equals("nothing_to_do"),"nothing to do");}

        // the item the player agreed to lock is known by its number, whatever happened to it since
        var asked=new szserver.inventory.ItemStack(20004,1,0,new byte[]{1});var fired=new szserver.inventory.ItemStack(20004,1,0,new byte[]{2});var number=new UUID(3,4);
        check(ItemCare.same(number,new UUID(3,4),asked,fired)&&!ItemCare.same(number,new UUID(3,5),asked,asked),"locked item by number");
        check(ItemCare.same(new UUID(0,0),new UUID(0,0),asked,asked)&&!ItemCare.same(new UUID(0,0),new UUID(0,0),asked,fired),"item without a number by contents");
        var here=new Inventory.Address(1,0,1);var there=new Inventory.Address(1,0,2);var third=new Inventory.Address(1,0,3);
        var twin=new ItemStack(20004,1,0,new byte[]{1});var another=new ItemStack(20004,1,0,new byte[]{1});
        var request=new ItemCare.Target(here,asked);
        ItemCare.NumberOf unnumbered=x->new UUID(0,0);
        check(ItemCare.locate(Map.of(here,twin,there,asked),request,unnumbered).equals(there),"track the requested twin after swap");
        check(ItemCare.locate(Map.of(here,twin,there,another),request,unnumbered).equals(here),"only one selected unnumbered stack");
        check(ItemCare.locate(Map.of(third,twin,there,another),request,unnumbered)==null,"no guess between indistinguishable copies");
        check(ItemCare.locate(Map.of(here,new ItemStack(20004,1,1,new byte[]{1})),request,unnumbered)==null,"metadata belongs to the identity");
        ItemCare.NumberOf numbered=x->x==twin?new UUID(3,5):number;
        check(ItemCare.locate(Map.of(here,twin,there,fired),request,numbered).equals(there),"moved weapon with changed ammo");
        check(ItemCare.locate(Map.of(here,twin),request,numbered)==null,"do not damage or bind the replacement weapon");
        var wear=new ItemCare.Wear(request,5).combine(new ItemCare.Wear(new ItemCare.Target(there,fired),2));
        check(wear.points()==7&&wear.target().stack()==fired,"wear follows the last state of the fired gun");
        var fresh=new LinkedHashMap<String,Object>(Map.of("id",(short)20004,"tag",new LinkedHashMap<String,Object>(Map.of("ndmg",.2,"personal_on_use",(byte)1))));
        check(ItemCare.own(fresh,"A")&&!ItemCare.own(fresh,"B")&&ItemNbt.tagsOf(fresh).equals(Map.of("ndmg",.2,"owner","A")),"one owner, wear stays");

        // the proto-artefact: its cell first, otherwise the piece that gives back what the window promised
        var pieces=new LinkedHashMap<Inventory.Address,Double>();pieces.put(here,.1);pieces.put(there,.2);pieces.put(third,.2);
        check(ArtefactWork.nearest(pieces,3,.2f).equals(third)&&ArtefactWork.nearest(pieces,2,.2f).equals(there)&&ArtefactWork.nearest(pieces,40,.1f).equals(here),"proto-artefact by cell and share");
        check(ArtefactWork.nearest(pieces,1,.2f).equals(there)&&ArtefactWork.nearest(Map.of(),1,.2f)==null,"moved proto-artefact, none left");

        // window cells
        var repair=new ServiceWindow(Services.REPAIR,7,"npc");check(repair.id==45&&repair.id!=LootPackets.WINDOW&&repair.slot(new Inventory.Address(1,0,0))&&!repair.slot(new Inventory.Address(1,0,1))&&!repair.slot(new Inventory.Address(2,0,0)),"one repair cell");
        var gun=new szserver.inventory.ItemStack(20004,1,0,new byte[0]);repair.cells.put(new Inventory.Address(1,0,0),new VendorCart.Ref(ItemCare.PRIMARY,gun,1));
        check(ItemCare.PRIMARY.equals(repair.worn(new Inventory.Address(2,6,0)))&&repair.worn(new Inventory.Address(1,0,0))==null&&repair.referenced(ItemCare.PRIMARY)&&repair.sources(x->true).equals(List.of(ItemCare.PRIMARY)),"worn gear in the mechanic's window");
        var lab=new ServiceWindow(Services.RESEARCH,7,"npc");check(lab.id==44&&lab.slot(new Inventory.Address(1,0,31))&&!lab.slot(new Inventory.Address(1,0,32))&&lab.slot(ServiceWindow.INPUT)&&lab.slot(ServiceWindow.MODIFIER)&&!lab.slot(new Inventory.Address(1,1,1))&&!lab.slot(ServiceWindow.OUTPUT)&&lab.slot(new Inventory.Address(4,0,0)),"cells of the researcher");check(lab.worn(new Inventory.Address(2,0,0))==null,"the researcher shows no worn gear");
        check(ServiceWindow.split(new Inventory.Address(3,5,0))&&!ServiceWindow.split(new Inventory.Address(3,6,0))&&!lab.slot(new Inventory.Address(3,0,0)),"split items are not references");
        lab.cells.put(new Inventory.Address(1,0,3),new VendorCart.Ref(new Inventory.Address(1,0,9),new szserver.inventory.ItemStack(16000,1,0,new byte[0]),1));lab.cells.put(new Inventory.Address(4,0,0),new VendorCart.Ref(new Inventory.Address(1,0,11),new szserver.inventory.ItemStack(16001,1,0,new byte[0]),1));
        check(lab.sources(ServiceWindow::grid).equals(List.of(new Inventory.Address(1,0,9)))&&lab.sources(ServiceWindow::charge).equals(List.of(new Inventory.Address(1,0,11)))&&lab.referenced(new Inventory.Address(1,0,9)),"cells point at the backpack");

        // generator: prices of the client's window, battery back to full
        var generator=new ServiceWindow(new szserver.world.World.Vec(1,2,3));check(generator.id==48&&generator.slot(new Inventory.Address(1,0,31))&&!generator.slot(new Inventory.Address(1,0,32))&&!generator.slot(new Inventory.Address(4,0,0)),"charging grid");
        double[] steps={5,4.5,4,3.5,3};check(ItemCare.scannerCharge(0,steps)==0&&ItemCare.scannerCharge(100,steps)==500&&ItemCare.scannerCharge(200,steps)==900&&ItemCare.scannerCharge(1000,steps)==4000&&ItemCare.scannerCharge(1950,steps)==6825,"scanner prices");
        check(ItemCare.detectorCharge(150,.02,6250)==125&&ItemCare.detectorCharge(150,1,6250)==6250&&ItemCare.detectorCharge(150,.001,6250)==0,"detector prices");
        byte[] battery=SignalPackets.withUsed(new byte[]{0,0,0,0,1,7},300,number);byte[] full=SignalPackets.full(battery);
        check(SignalPackets.used(battery)==300&&SignalPackets.used(full)==0&&full.length==battery.length&&Arrays.equals(Arrays.copyOfRange(full,4,full.length),Arrays.copyOfRange(battery,4,battery.length)),"only the battery changes");

        // every service NPC of the default world is known
        var root=com.google.gson.JsonParser.parseString(LivingWorld.DEFAULTS).getAsJsonObject();int services=0;var kinds=new TreeSet<String>();
        for(var e:root.getAsJsonArray("traders")){String id=e.getAsJsonObject().get("trader").getAsString();if(id.startsWith("service_")){check(Services.of(id)!=null,"unknown service "+id);services++;kinds.add(id);}}
        check(services==83&&kinds.size()==Services.values().length-2,"service NPCs in the defaults: "+services+" "+kinds);
        // air chunks: position, own revision, readable by the Rust converter
        byte[] air=VoidChunks.record(301,-304);var at=java.nio.ByteBuffer.wrap(air);
        check(at.getInt(0)==301&&at.getInt(4)==-304&&at.getInt(air.length-12)==301&&at.getInt(air.length-8)==-304&&new UUID(at.getLong(17),at.getLong(25)).equals(VoidChunks.revision(301,-304))&&!VoidChunks.revision(1,2).equals(VoidChunks.revision(2,1)),"air chunk");
        var rust=java.nio.ByteBuffer.wrap(RustChunks.mapChunks(Wire.bytes(out->{out.writeInt(1);out.write(air);})));check(rust.getInt()==1&&rust.getInt()==301&&rust.getInt()==-304,"air chunk for the Rust client");
        // pose: one attribute, kept by the converter
        byte[] pose=szserver.client.NpcVisuals.pose(5,77,"npc_bar_anim:sit_floor_2"),wanted=Wire.bytes(out->{out.writeFloat(0);out.writeUTF("npc_bar_anim");out.writeUTF("sit_floor_2");});
        check(new String(pose,java.nio.charset.StandardCharsets.ISO_8859_1).contains(new String(wanted,java.nio.charset.StandardCharsets.ISO_8859_1)),"pose value");
        byte[] both=RustEntities.attributes(5,77,new TreeMap<>(Map.of(14,wanted,3,new byte[]{66,(byte)200,0,0})),RustEntities.FIRST);check(RustEntities.attributeId(14)==14&&new String(both,java.nio.charset.StandardCharsets.ISO_8859_1).contains(new String(wanted,java.nio.charset.StandardCharsets.ISO_8859_1)),"pose for the Rust client");
        System.out.println("ServiceTests passed");
    }
}
