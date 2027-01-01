package szserver.net;

import java.io.DataOutput;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import szserver.client.ClientPackets;

/** The shipped client's party, notifications, and profile RPC. */
final class NativeSocialPackets {
    private static final int RADAR_PLAYER_COUNT = 1065; // 1044953185

    /** Party packets of the client, kit numbers. All but ACCEPT come inside the envelope 1548. */
    static final int INVITE=1464,ACCEPT=718,LEAVE=1927,KICK=490,DISSOLVE=1890,SUGGEST=1505,JOIN=1476,JOIN_ANSWER=1608,WAYPOINT_ADD=126,WAYPOINT_REMOVE=1365;

    record Member(String name, String alliance, int color) {}
    record Position(String name,float x,float z,float yaw,float health,boolean down) {}

    /** world = the UUID this viewer got in its own location packet: the same one gives bright icons. */
    static byte[] roster(long id,String leader,UUID world,String location,List<Member> members,List<String> invited) {
        return Wire.dynamic("79023142",Wire.bytes(out->{
            out.writeLong(id);out.writeInt(0); // OPENWORLD_PARTY
            out.writeInt(invited.size());for(String name:invited)out.writeUTF(name);
            out.writeInt(members.size());
            for(Member member:members){
                out.writeBoolean(true); // no clan tag
                out.writeUTF(member.name());out.writeUTF(member.alliance());
                out.writeBoolean(false);out.writeLong(world.getMostSignificantBits());out.writeLong(world.getLeastSignificantBits());
                out.writeBoolean(false);out.writeByte(0);out.writeByte(255);out.writeUTF(location);out.writeUTF("");
                out.writeInt(member.color());out.writeShort(0);out.writeByte(0);out.writeInt(0);
            }
            out.writeUTF(leader);
        }));
    }

    static byte[] clear() {return Wire.dynamic("370412294",new byte[0]);}

    static byte[] positions(List<Position> positions) {
        return Wire.dynamic("385491619",Wire.bytes(out->{
            out.writeInt(positions.size());
            for(Position position:positions){
                out.writeUTF(position.name());out.writeFloat(position.x());out.writeFloat(position.z());
                out.writeByte((int)(position.yaw()*256f/360f));
                out.writeByte((int)(Math.max(0f,Math.min(1f,position.health()))*255f));
                out.writeByte(255);out.writeBoolean(position.down()); // 255 = armour is whole
            }
        }));
    }

    static byte[] waypoints(List<PlayerSquads.Waypoint> points) {
        return Wire.dynamic("375248200",Wire.bytes(out->{
            out.writeInt(points.size());
            for(var point:points){out.writeInt(point.id());out.writeFloat(point.x());out.writeFloat(point.y());out.writeFloat(point.z());out.writeUTF(point.title());out.writeUTF(point.owner());}
        }));
    }

    static byte[] invitation(long id,String from,String alliance,long now) {
        return notice("party",now,out->{
            tag(out,"type","invited");tag(out,"Player",from);tag(out,"LeaderAlliance",alliance);
            out.writeByte(4);out.writeUTF("PartyId");out.writeLong(id);
        });
    }
    /** For the leader: a member wants the target in the party. "Yes" sends an ordinary invitation. */
    static byte[] suggestion(String member,String target,long now){return notice("party",now,out->{tag(out,"type","suggestion");tag(out,"Player",member);tag(out,"target",target);});}
    static byte[] joinRequest(String player,long now){return notice("party",now,out->{tag(out,"type","join_request");tag(out,"Player",player);});}
    static byte[] kicked(String leader,long now){return notice("party",now,out->{tag(out,"type","kicked");tag(out,"Player",leader);});}
    /** Yes or no comes back as {@link FriendPackets#ANSWER}. */
    static byte[] friendRequest(String from,long now){return notice("friends",now,out->tag(out,"Author",from));}

    private interface Tags {void write(DataOutput out)throws IOException;}
    private static byte[] notice(String kind,long now,Tags tags) {
        return Wire.dynamic("56596781",Wire.bytes(out->{
            out.writeInt(0);out.writeUTF(kind);out.writeLong(now);out.writeLong(now+60_000);
            out.writeByte(10);out.writeUTF("");tags.write(out);out.writeByte(0);
        }));
    }

    /** Notification kind "ejection" {type:"alert", state:int, index:int}; text and sound are in the client's ejection.json. */
    static byte[] ejectionAlert(int state,int index,long now){
        return Wire.dynamic("56596781",Wire.bytes(out->{
            out.writeInt(0);out.writeUTF("ejection");out.writeLong(now);out.writeLong(now+60_000);
            out.writeByte(10);out.writeUTF("");
            tag(out,"type","alert");
            out.writeByte(3);out.writeUTF("state");out.writeInt(state);
            out.writeByte(3);out.writeUTF("index");out.writeInt(index);
            out.writeByte(0);
        }));
    }

    /** Notification kind "snowstorm" {type:"start"|"end", index:int}; text and sound are in the client's snowstorm.json. */
    static byte[] snowstormAlert(boolean start,int index,long now){
        return Wire.dynamic("56596781",Wire.bytes(out->{
            out.writeInt(0);out.writeUTF("snowstorm");out.writeLong(now);out.writeLong(now+60_000);
            out.writeByte(10);out.writeUTF("");
            tag(out,"type",start?"start":"end");
            out.writeByte(3);out.writeUTF("index");out.writeInt(index);
            out.writeByte(0);
        }));
    }

    static byte[] notification(String title,String message,long now){return notification(new Notices.Notice(title,message),now);}
    static byte[] notification(Notices.Notice notice,long now){return notification(notice,now,null);}
    /** replace: UUID in uuidM/uuidL (TAG_Long); the client drops older toasts with the same one. */
    /** Toast whose message is an item stack component (localized item name). */
    static byte[] itemNotice(String title,int itemId,long now,java.util.UUID replace){
        return Wire.dynamic("56596781",Wire.bytes(out->{
            out.writeInt(0);out.writeUTF("generic");out.writeLong(now);out.writeLong(now+60_000);
            out.writeByte(10);out.writeUTF("");
            literal(out,"title",title);
            out.writeByte(10);out.writeUTF("msg");out.writeByte(1);out.writeUTF("type");out.writeByte(2);
            out.writeByte(3);out.writeUTF("itemId");out.writeInt(itemId);out.writeByte(3);out.writeUTF("metadata");out.writeInt(0);out.writeByte(0);
            tag(out,"icon_id","gift");
            if(replace!=null){out.writeByte(4);out.writeUTF("uuidM");out.writeLong(replace.getMostSignificantBits());out.writeByte(4);out.writeUTF("uuidL");out.writeLong(replace.getLeastSignificantBits());}
            out.writeByte(0);
        }));
    }
    static byte[] notification(Notices.Notice notice,long now,java.util.UUID replace){
        return Wire.dynamic("56596781",Wire.bytes(out->{
            out.writeInt(0);out.writeUTF("generic");out.writeLong(now);out.writeLong(now+60_000); // valid until; shown for 10 s
            out.writeByte(10);out.writeUTF("");
            literal(out,"title",notice.title());literal(out,"msg",notice.message());
            if(notice.icon()!=null)tag(out,"icon_id",notice.icon());
            if(notice.color()!=0){out.writeByte(3);out.writeUTF("headerColor");out.writeInt(notice.color());}
            if(notice.sound()!=null)tag(out,"sound",notice.sound());
            if(replace!=null){out.writeByte(4);out.writeUTF("uuidM");out.writeLong(replace.getMostSignificantBits());out.writeByte(4);out.writeUTF("uuidL");out.writeLong(replace.getLeastSignificantBits());}
            out.writeByte(0);
        }));
    }
    /** S2C 1417: "+N" counter; amounts within about 4.6 s merge. Only currencies with a client counter template are shown. */
    static byte[] currencyEarned(String currency,long amount){
        int value=(int)Math.max(Integer.MIN_VALUE,Math.min(Integer.MAX_VALUE,amount));
        return Wire.dynamic("389204256",Wire.bytes(out->{out.writeBoolean(false);out.writeUTF(currency);out.writeInt(value);}));
    }
    private static void literal(DataOutput out,String field,String text)throws IOException{
        out.writeByte(10);out.writeUTF(field);
        out.writeByte(1);out.writeUTF("type");out.writeByte(0); // native TEXT
        tag(out,"text",text);out.writeByte(0);
    }
    static byte[] radarPlayers(int count) {
        return Wire.frame(RADAR_PLAYER_COUNT,radarPlayerCountBody(count));
    }

    private static byte[] radarPlayerCountBody(int count) {
        return Wire.bytes(out->out.writeInt(count));
    }

    static byte[] equipment(String player,List<String> titles) {
        return Wire.dynamic("szmods.bridge.ProfileEquipment",Wire.bytes(out->{
            out.writeUTF(player);out.writeByte(titles.size());
            for(String title:titles)out.writeUTF(title);
        }));
    }

    private static void tag(DataOutput out,String key,String value)throws IOException {
        out.writeByte(8);out.writeUTF(key);out.writeUTF(value);
    }

    static void verify(ClientPackets client)throws Exception {
        for(int count:new int[]{1,32,256,Integer.MAX_VALUE}){
            byte[] body=radarPlayerCountBody(count);
            if(!Arrays.equals(body,client.roundTrip("1044953185",body)))
                throw new IOException("invalid_radar_player_count");
        }
        for(byte[] frame:List.of(
            GamePackets.openWorld(),GamePackets.hit(true,120,false,false),
            roster(1,"Player",new UUID(0,1),"BSCPCRAFT",List.of(new Member("Player","stalkers",0)),List.of("Guest")),
            positions(List.of(new Position("Guest",1,2,90,1,true))),waypoints(List.of(new PlayerSquads.Waypoint(1,1,2,3,"Точка","Guest"))),
            snowstormAlert(true,0,10_000),invitation(1,"Player","stalkers",10_000),suggestion("Player","Guest",10_000),joinRequest("Guest",10_000),kicked("Player",10_000),friendRequest("Guest",10_000),
            FriendPackets.relation("Guest","stalkers",FriendPackets.Relation.FRIEND),FriendPackets.online("Guest",0),FriendPackets.online("Guest",10_000),notification("Игрок на сервере","Player вошёл в мир",10_000),
            notification(new Notices.Notice("Внимание","Выброс скоро","ejection","stalker:ejection.alert_emission_preparation_a",0xFF5533),10_000),currencyEarned("money",500),notification(new Notices.Notice("Шавки","Убить слепых псов: 3/6","quest_white",null,0),10_000,java.util.UUID.nameUUIDFromBytes(new byte[]{1})),ejectionAlert(2,7,10_000),clear())){
            var framed=ByteBuffer.wrap(frame);
            Wire.varint(framed);
            if(Wire.varint(framed)!=5)throw new IOException("invalid_social_frame");
            var payload=Wire.input(Arrays.copyOfRange(frame,framed.position(),frame.length));
            String type=payload.readUTF();
            client.roundTrip(type,payload.readAllBytes());
        }
    }

    private NativeSocialPackets() {}
}
