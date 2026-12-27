package szserver.net;

import java.util.*;
import java.util.function.ToIntFunction;
import szserver.world.World;

/**
 * Notice boards of the bases (map object doska_a1). Using one sends PacketCFGameObjectInteract with its UUID;
 * PacketFCContractsList opens the contract window.
 */
final class NoticeBoards {
    /** place = settlement id of settlements.json. */
    record Board(String place,UUID object,World.Vec at){}
    static final double REACH=8;
    private static final List<Board> ALL=List.of(
        board("garage","afebca96-09ec-4800-b1c8-f3289f0fd627",7312.50,65.00,-3136.63),
        board("rostok","cf4a8a3d-bc8e-41dc-b7b4-6411e16c4e5a",-1599.53,65.17,-5048.52),
        board("bar_sever","31bd3a05-5ab3-431a-91af-afb736133856",-1337.11,63.00,-5272.48),
        board("merc","27d993e2-0b63-4dbb-9d7d-5a4c0d7c2f79",4788.80,69.25,-4823.63),
        board("duty","957009a7-1886-4813-adba-1524a60676e9",5177.17,71.31,-4830.68),
        board("freedom","4bce013c-948c-4ece-b66e-02e6c20d8a90",4690.65,75.50,-4482.58),
        board("covenant","6e15f8d3-8532-4459-b66c-33f55188986c",5074.63,69.07,-4444.00));
    private static Board board(String place,String id,double x,double y,double z){return new Board(place,UUID.fromString(id),new World.Vec(x,y,z));}
    private NoticeBoards(){}
    static List<Board> all(){return ALL;}
    static Board of(String place){for(var b:ALL)if(b.place.equals(place))return b;return null;}
    static Board of(UUID object){for(var b:ALL)if(b.object.equals(object))return b;return null;}
    /** Nearest board within radius, or null. */
    static Board near(double x,double z,double radius){Board best=null;double d=radius;for(var b:ALL){double n=Math.hypot(b.at.x()-x,b.at.z()-z);if(n<=d){d=n;best=b;}}return best;}
    static boolean reach(Board b,double[] pos){return b!=null&&Math.hypot(Math.hypot(b.at.x()-pos[0],b.at.z()-pos[2]),b.at.y()-pos[1])<=REACH;}
    /** Task group for a player faction; "" = all. */
    static String side(String faction){return faction==null?"":switch(faction){case "stalker","duty","freedom"->"stalker";case "bandit","merc","covenant"->"bandit";default->"";};}

    /** Opens the window or replaces its cards. goal = text and progress of a task, spot = its target or null, item = item id of a name or -1. */
    static byte[] window(Board board,int level,List<Contracts.Place> places,boolean full,String fullReason,java.util.function.Function<Contracts.Place,String> goal,
                         java.util.function.Function<Contracts.Place,World.Vec> spot,ToIntFunction<String> item){return window(board,level,places,full,fullReason,goal,spot,item,p->0);}
    static byte[] window(Board board,int level,List<Contracts.Place> places,boolean full,String fullReason,java.util.function.Function<Contracts.Place,String> goal,
                         java.util.function.Function<Contracts.Place,World.Vec> spot,ToIntFunction<String> item,ToIntFunction<Contracts.Place> reputation){
        var slots=new ArrayList<ContractPackets.Slot>();
        for(var p:places){
            if(p.def()==null){slots.add(ContractPackets.Slot.cooldown(p.id(),p.number(),p.until()));continue;}
            var d=p.def();var post=d.posting();var lines=new ArrayList<ContractPackets.Line>();
            post.items().forEach((name,count)->{int id=item.applyAsInt(name);if(id>=0)lines.add(ContractPackets.Line.item(id,count));});
            if(d.reward()>0)lines.add(ContractPackets.Line.money(d.reward()));
            int points=reputation.applyAsInt(p);if(points>0)lines.add(ContractPackets.Line.reputation(points,board.place()));
            var title=key(post.titleKey(),"title");var text=ContractPackets.Text.of(goal.apply(p));
            var at=p.active()==null?null:spot.apply(p);
            var card=new ContractPackets.Contract(post.real(),key(post.real(),"name"),post.weekly()?ContractPackets.Category.weekly(title,text):ContractPackets.Category.daily(title,text),null,
                at==null?null:new float[]{(float)at.x(),(float)at.y(),(float)at.z()},null,post.picture(),new ContractPackets.Reward(List.of(),lines),ContractPackets.GREEN);
            slots.add(p.active()!=null?ContractPackets.Slot.taken(p.id(),p.number(),card,p.until())
                :full?ContractPackets.Slot.blocked(p.id(),p.number(),card,p.until(),ContractPackets.Text.of(fullReason)):ContractPackets.Slot.open(p.id(),p.number(),card,p.until()));
        }
        return ContractPackets.list(ContractPackets.Board.tasks("board:"+board.place(),ContractPackets.Text.key("settlement.id."+board.place()+".title"),level,ContractPackets.sorted(slots,false)));
    }
    private static ContractPackets.Text key(String id,String part){return ContractPackets.Text.key("quest_contract."+id+"."+part);}
}
