package szserver.world;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.GZIPInputStream;

/**
 * New Year decorations of the bases: placed objects that are not in the captured map.
 * Resource decorations.tsv.gz, one row each: "c condition" (leave these objects out), "- uuid" (taken away),
 * "n uuid number" (other picture number, the digit of the year), "+ name chunkX chunkZ uuid record".
 * Outside the season the captured decorations are left out as well.
 */
final class SeasonDecor {
    static final SeasonDecor NONE=new SeasonDecor(false,Set.of(),Set.of(),Map.of(),Map.of(),0);
    private static final String SET="decor/new_year";
    private final boolean on;private final int unread;
    private final Set<String> conditions;private final Set<UUID> gone;private final Map<UUID,Integer> pictures;private final Map<Long,List<byte[]>> added;
    private final AtomicLong dropped=new AtomicLong();
    private SeasonDecor(boolean on,Set<String> conditions,Set<UUID> gone,Map<UUID,Integer> pictures,Map<Long,List<byte[]>> added,int unread){
        this.on=on;this.conditions=conditions;this.gone=gone;this.pictures=pictures;this.added=added;this.unread=unread;
    }

    /** "auto" = 1 December to 31 January, Moscow time. */
    static boolean season(String setting){return season(setting,LocalDate.now(ZoneId.of("Europe/Moscow")));}
    static boolean season(String setting,LocalDate day){
        return switch(setting==null?"auto":setting.strip()){
            case "on"->true;case "off"->false;case "auto"->day.getMonthValue()==12||day.getMonthValue()==1;
            default->throw new IllegalArgumentException("world.newYear must be auto, on or off");};
    }
    /** The record as the running game reads it. */
    interface Reader{byte[] read(byte[] record,SceneRegistry.Definition definition);}
    static SeasonDecor load(String setting,SceneRegistry.Manifest target,Reader reader)throws IOException{
        try(var in=SeasonDecor.class.getResourceAsStream("decorations.tsv.gz")){
            return in==null?NONE:read(new GZIPInputStream(in),season(setting),target,reader);
        }
    }
    static SeasonDecor read(InputStream in,boolean on,SceneRegistry.Manifest target,Reader reader)throws IOException{
        var conditions=new HashSet<String>();var gone=new HashSet<UUID>();var pictures=new HashMap<UUID,Integer>();var added=new HashMap<Long,List<byte[]>>();
        int unread=0;var rows=new BufferedReader(new InputStreamReader(in,StandardCharsets.UTF_8));
        for(String line;(line=rows.readLine())!=null;){
            if(line.isBlank()||line.startsWith("#"))continue;String[] p=line.split("\t");
            switch(p[0]){
                case "c"->conditions.add(p[1]);
                case "-"->gone.add(id(p[1]));
                case "n"->pictures.put(id(p[1]),Integer.parseInt(p[2]));
                case "+"->{
                    // An object the installed game does not know is skipped.
                    var definition=target.names().get(p[1]);if(!on||definition==null)continue;
                    byte[] record=HexFormat.of().parseHex(p[5]);ByteBuffer.wrap(record).putShort((short)definition.id());
                    if(!SceneObject.prefix(record).identity().equals(id(p[4])))throw new IOException("decoration_identity:"+p[4]);
                    try{record=reader.read(record,definition);}catch(IllegalArgumentException unknown){unread++;continue;}
                    added.computeIfAbsent(BlockOverlays.key(Integer.parseInt(p[2]),Integer.parseInt(p[3])),k->new ArrayList<>()).add(record);
                    gone.add(id(p[4])); // the captured copy of the same object is older
                }
                default->throw new IOException("decoration_row:"+p[0]);
            }
        }
        return new SeasonDecor(on,Set.copyOf(conditions),Set.copyOf(gone),Map.copyOf(pictures),added,unread);
    }
    private static UUID id(String hex){return new UUID(Long.parseUnsignedLong(hex.substring(0,16),16),Long.parseUnsignedLong(hex.substring(16),16));}

    /** Frames of one chunk, already with the ids of the running game. */
    List<byte[]> captured(List<byte[]> frames){
        if(this==NONE)return frames;
        List<byte[]> kept=null;
        for(int n=0;n<frames.size();n++){
            byte[] frame=frames.get(n);var prefix=SceneObject.prefix(frame);String condition=condition(frame,prefix);
            boolean drop=on&&gone.contains(prefix.identity())||conditions.contains(condition)||!on&&condition.startsWith(SET);
            Integer picture=on?pictures.get(prefix.identity()):null;
            if(kept==null&&(drop||picture!=null))kept=new ArrayList<>(frames.subList(0,n));
            if(drop){dropped.incrementAndGet();continue;}
            if(picture!=null){frame=frame.clone();frame[pictureAt(frame,prefix)]=(byte)(int)picture;}
            if(kept!=null)kept.add(frame);
        }
        return kept==null?frames:kept;
    }
    List<byte[]> with(int x,int z,List<byte[]> frames){
        var more=added.get(BlockOverlays.key(x,z));if(more==null)return frames;
        var all=new ArrayList<byte[]>(frames);all.addAll(more);return all;
    }
    private static String condition(byte[] frame,SceneObject.Prefix prefix){
        if((prefix.flags()&0x1000)==0)return "";ByteBuffer in=ByteBuffer.wrap(frame);in.position(prefix.transformAt()+49);
        byte[] text=ScenePayload.utf(in);return new String(text,2,text.length-2,StandardCharsets.UTF_8);
    }
    private static int pictureAt(byte[] frame,SceneObject.Prefix prefix){
        int at=prefix.transformAt()+49;ByteBuffer in=ByteBuffer.wrap(frame);
        if((prefix.flags()&0x1000)!=0)at+=2+Short.toUnsignedInt(in.getShort(at));
        if((prefix.flags()&0x800)!=0)at++;
        return at+1;
    }
    Map<String,Object> metrics(){int n=0;for(var list:added.values())n+=list.size();return Map.of("on",on,"objects",n,"chunks",added.size(),"unread",unread,"leftOut",dropped.get());}
}
