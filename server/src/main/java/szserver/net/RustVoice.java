package szserver.net;

import java.io.IOException;

/** Voice packets of the Rust client: RequestCBVoiceChannelJoin and its answer. The sound itself goes through szserver.voice.SpeakHost. */
final class RustVoice {
    /** Not a packet of the game: the join request as RustDialect hands it to the server. */
    static final int JOIN_REQUEST=-61;
    static final int PARTY=1,ECHO=6,NEAR=7;
    /** EntityPlayer_isInLocationVoice, sent by the client; without it the others see him as somebody without voice. */
    static final int NEAR_ATTRIBUTE=10000+494;
    /** Blocks. Same distance as the voice of the Java client; the full volume radius is ours. */
    static final float RANGE=50,FULL=4;
    private static final int PLAIN=0,PLACED=1,ECHO_ROOM=2,LINEAR=1;

    record Join(int number,int channel){}
    static boolean current(Join join,String room,Long party){
        return room!=null&&(join.channel()!=PARTY||party!=null&&room.equals("party-"+party));
    }
    /** {i32 number; u16 type; i32 channel; u8 absent, [UTF failed node]; tail}; null = not usable. */
    static Join join(byte[] body)throws IOException{
        var in=Wire.input(body);int number=in.readInt();in.readUnsignedShort();int channel=in.readInt();return channel<0||channel>NEAR?null:new Join(number,channel);
    }
    /** endpoint null = no room now, the client asks again later. */
    static byte[] reply(Join join,String room,String endpoint,szserver.voice.SpeakHost.Seat seat){
        return Wire.bytes(o->{
            o.writeInt(join.number());o.writeShort(127);o.writeBoolean(true);
            if(endpoint==null){o.writeByte(1);return;}
            o.writeByte(0);o.writeUTF(room);o.writeUTF("local");o.writeByte(0);o.writeUTF(endpoint);
            o.writeByte(1);o.writeByte(1); // no way through a relay of the game's owner
            o.writeLong(seat.session());o.writeInt(seat.key().length);o.write(seat.key());o.writeInt(seat.ticket().length);o.write(seat.ticket());
            boolean near=join.channel()==NEAR;o.writeInt(near?PLACED:join.channel()==ECHO?ECHO_ROOM:PLAIN);o.writeFloat(near?RANGE:0);o.writeFloat(near?FULL:0);o.writeInt(LINEAR);
        });
    }
}
