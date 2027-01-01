package szserver.inventory;

import java.nio.ByteBuffer;
import java.util.Arrays;

/** Native item properties: {i8 n; n * (i8 key, value)}. */
public final class StackProperties {
    /** Value types of properties 1..58: B byte, i int, l long, b bool, U text, u UUID, L text list, f float. */
    public static final String TYPES="UiLUUUbbbbbblbbibLUUUBbbblbbbbbibbbibbbuiUllbbLiBbbiibUfii";
    static final int NO_DELETE=38,DELETE_TIME=44;
    private StackProperties(){}

    /** Position of this property's key, or -1. */
    private static int find(byte[] properties,int wanted){
        try{
            var in=ByteBuffer.wrap(properties);int n=in.get();
            for(int i=0;i<n;i++){
                int at=in.position(),key=in.get();
                switch(TYPES.charAt(key-1)){
                    case 'B','b'->skip(in,1);case 'i','f'->skip(in,4);case 'l'->skip(in,8);case 'u'->skip(in,16);
                    case 'U'->skip(in,in.getShort()&0xffff);
                    case 'L'->{int k=in.getInt();for(int j=0;j<k;j++)skip(in,in.getShort()&0xffff);}
                    default->throw new IllegalArgumentException("item_property_type");
                }
                if(key==wanted)return at;
            }
            return -1;
        }catch(java.nio.BufferUnderflowException|IndexOutOfBoundsException damaged){throw new IllegalArgumentException("item_properties");}
    }
    private static void skip(ByteBuffer in,int bytes){if(bytes>in.remaining())throw new IllegalArgumentException("item_properties");in.position(in.position()+bytes);}

    static boolean flag(byte[] properties,int key){int at=find(properties,key);return at>=0&&properties[at+1]!=0;}
    /** 0 = not set. */
    static long time(byte[] properties,int key){int at=find(properties,key);return at<0?0:ByteBuffer.wrap(properties).getLong(at+1);}
    /** time 0 removes the property. */
    static byte[] time(byte[] properties,int key,long time){
        int at=find(properties,key);byte[] out=properties;
        if(at>=0){out=new byte[properties.length-9];System.arraycopy(properties,0,out,0,at);System.arraycopy(properties,at+9,out,at,out.length-at);out[0]--;}
        if(time==0)return out;
        if(out[0]==Byte.MAX_VALUE)throw new IllegalArgumentException("item_properties");
        byte[] grown=Arrays.copyOf(out,out.length+9);grown[0]++;grown[out.length]=(byte)key;ByteBuffer.wrap(grown).putLong(out.length+1,time);return grown;
    }
}
