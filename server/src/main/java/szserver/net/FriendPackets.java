package szserver.net;

import java.io.DataInputStream;
import java.io.DataOutput;
import java.io.IOException;
import java.util.Collection;

/** Friend list bodies in kit form. Nullable values start with a byte: 0 = value follows, 1 = absent. */
final class FriendPackets {
    /** Client packets, inside the envelope 1548. */
    static final int ADD=716,REMOVE=1558,ANSWER=1653;
    /** Requests (packet 785) and their replies. */
    static final int LIST=20,LIST_REPLY=21,SEARCH=14,SEARCH_REPLY=48;

    /** Order = number on the wire. REQUESTER: they asked me. REQUESTED: I asked them. NONE removes the row. */
    enum Relation {REQUESTER,REQUESTED,FRIEND,NONE}
    /** seen = wall ms of the last visit, 0 = online now. */
    record Row(String name,String alliance,Relation relation,long seen){}
    record Answer(String name,boolean accepted){}

    static byte[] list(Collection<Row> rows){return Wire.bytes(out->{
        out.writeInt(rows.size());
        for(var row:rows){out.writeUTF(row.name());out.writeUTF(row.alliance());out.writeInt(row.relation().ordinal());moment(out,row.seen());out.writeInt(0);}
    });}
    /** null = nobody of that name. */
    static byte[] found(Row row){return Wire.bytes(out->{
        out.writeBoolean(row!=null);out.writeUTF(row==null?"":row.name());out.writeUTF(row==null?"":row.alliance());moment(out,row==null?0:row.seen());out.writeInt(0);
    });}
    /** A row that is new for the client counts as online; {@link #online} corrects it. */
    static byte[] relation(String name,String alliance,Relation relation){return Wire.dynamic("595052698",Wire.bytes(out->{
        out.writeUTF(name);out.writeUTF(alliance);out.writeInt(0);out.writeInt(relation.ordinal());
    }));}
    static byte[] online(String name,long seen){return Wire.dynamic("1015834093",Wire.bytes(out->{out.writeUTF(name);moment(out,seen);}));}

    static String name(byte[] body)throws IOException{var in=Wire.input(body);String name=text(in);if(in.available()!=0)throw new IOException("friend_name");return name;}
    static Answer answer(byte[] body)throws IOException{var in=Wire.input(body);var answer=new Answer(text(in),in.readBoolean());if(in.available()!=0)throw new IOException("friend_answer");return answer;}
    static String text(DataInputStream in)throws IOException{String text=in.readUTF();if(text.length()>96)throw new IOException("text_limit");return text;}
    private static void moment(DataOutput out,long at)throws IOException{out.writeBoolean(at==0);if(at!=0){out.writeLong(Math.floorDiv(at,1000L));out.writeInt((int)Math.floorMod(at,1000L)*1_000_000);}}
    private FriendPackets(){}
}
