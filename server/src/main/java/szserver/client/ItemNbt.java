package szserver.client;

import java.io.*;
import java.util.*;

/** Item tags as plain Java values (Byte, Short, Integer, Long, Float, Double, byte[], String, List, Map, int[]). */
public final class ItemNbt {
    private ItemNbt(){}
    public static Map<String,Object> read(byte[] raw)throws IOException{
        if(raw.length==0)return new LinkedHashMap<>();
        var in=new DataInputStream(new ByteArrayInputStream(raw));int type=in.readUnsignedByte();if(type==0)return new LinkedHashMap<>();
        if(type!=10)throw new IOException("item_nbt_root");in.readUTF();var out=compound(in,0);if(in.available()!=0)throw new IOException("item_nbt_tail");return out;
    }
    public static byte[] write(Map<String,Object> root)throws IOException{
        var bytes=new ByteArrayOutputStream();var out=new DataOutputStream(bytes);out.writeByte(10);out.writeUTF("");payload(out,root);return bytes.toByteArray();
    }
    private static Map<String,Object> compound(DataInputStream in,int depth)throws IOException{
        if(depth>32)throw new IOException("item_nbt_depth");var out=new LinkedHashMap<String,Object>();
        for(int type;(type=in.readUnsignedByte())!=0;){String name=in.readUTF();out.put(name,payload(in,type,depth+1));}
        return out;
    }
    private static Object payload(DataInputStream in,int type,int depth)throws IOException{
        return switch(type){
            case 1->in.readByte();case 2->in.readShort();case 3->in.readInt();case 4->in.readLong();case 5->in.readFloat();case 6->in.readDouble();
            case 7->{byte[] b=new byte[size(in)];in.readFully(b);yield b;}
            case 8->in.readUTF();
            case 9->{int kind=in.readUnsignedByte(),n=size(in);if(depth>32)throw new IOException("item_nbt_depth");var list=new TypedList(kind);for(int i=0;i<n;i++)list.add(payload(in,kind,depth+1));yield list;}
            case 10->compound(in,depth);
            case 11->{int[] v=new int[size(in)];for(int i=0;i<v.length;i++)v[i]=in.readInt();yield v;}
            default->throw new IOException("item_nbt_type_"+type);
        };
    }
    private static int size(DataInputStream in)throws IOException{int n=in.readInt();if(n<0||n>1<<20)throw new IOException("item_nbt_size");return n;}
    /** Keeps the element type of an empty list. */
    static final class TypedList extends ArrayList<Object>{final int kind;TypedList(int kind){this.kind=kind;}}
    private static int type(Object v){
        return v instanceof Byte?1:v instanceof Short?2:v instanceof Integer?3:v instanceof Long?4:v instanceof Float?5:v instanceof Double?6:v instanceof byte[]?7:v instanceof String?8:v instanceof List?9:v instanceof Map?10:v instanceof int[]?11:0;
    }
    @SuppressWarnings("unchecked") private static void payload(DataOutputStream out,Object v)throws IOException{
        if(v instanceof Byte b)out.writeByte(b);else if(v instanceof Short s)out.writeShort(s);else if(v instanceof Integer i)out.writeInt(i);else if(v instanceof Long l)out.writeLong(l);
        else if(v instanceof Float f)out.writeFloat(f);else if(v instanceof Double d)out.writeDouble(d);else if(v instanceof byte[] b){out.writeInt(b.length);out.write(b);}
        else if(v instanceof String s)out.writeUTF(s);else if(v instanceof int[] a){out.writeInt(a.length);for(int i:a)out.writeInt(i);}
        else if(v instanceof List<?> l){out.writeByte(l.isEmpty()?(l instanceof TypedList t?t.kind:0):type(l.get(0)));out.writeInt(l.size());for(Object o:l)payload(out,o);}
        else if(v instanceof Map<?,?> m){for(var e:((Map<String,Object>)m).entrySet()){int t=type(e.getValue());if(t==0)throw new IOException("item_nbt_value");out.writeByte(t);out.writeUTF(e.getKey());payload(out,e.getValue());}out.writeByte(0);}
        else throw new IOException("item_nbt_value");
    }
    /** Tags of a saved item {id, Count, Damage, tag{...}}. */
    @SuppressWarnings("unchecked") public static Map<String,Object> tagsOf(Map<String,Object> item)throws IOException{
        if(!item.containsKey("id"))throw new IOException("item_nbt_not_an_item");return item.get("tag") instanceof Map<?,?> tags?(Map<String,Object>)tags:Map.of();
    }
    public static double number(Map<String,Object> tags,String name,double fallback){return tags.get(name) instanceof Number n?n.doubleValue():fallback;}
}
