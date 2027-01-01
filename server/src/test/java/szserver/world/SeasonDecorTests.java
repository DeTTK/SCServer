package szserver.world;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.*;

public final class SeasonDecorTests {
    private static void check(boolean ok,String what){if(!ok)throw new AssertionError(what);}
    private static byte[] frame(int id,UUID uuid,String condition,int picture)throws IOException{
        var bytes=new ByteArrayOutputStream();var out=new DataOutputStream(bytes);
        out.writeShort(id);out.writeInt(condition.isEmpty()?0:0x1000);out.writeByte(4);out.writeInt(77);
        out.writeLong(uuid.getMostSignificantBits());out.writeLong(uuid.getLeastSignificantBits());
        for(int n=0;n<12;n++)out.writeFloat(n%4==0&&n<9?1:0);
        out.writeByte(0);if(!condition.isEmpty())out.writeUTF(condition);out.writeByte(0);out.writeByte(picture);
        out.write(new byte[]{10,0,0,0,0,0,0,0});return bytes.toByteArray();
    }
    private static String hex(UUID id){return id.toString().replace("-","");}
    private static Set<UUID> ids(List<byte[]> frames){var ids=new HashSet<UUID>();for(var f:frames)ids.add(SceneObject.prefix(f).identity());return ids;}
    public static void main(String[] args)throws Exception{
        check(SeasonDecor.season("auto",LocalDate.of(2026,12,1))&&SeasonDecor.season(null,LocalDate.of(2027,1,31)),"winter");
        check(!SeasonDecor.season("auto",LocalDate.of(2027,2,1))&&!SeasonDecor.season("off",LocalDate.of(2026,12,30))&&SeasonDecor.season("on",LocalDate.of(2027,6,1)),"setting");
        var data=java.nio.file.Files.createTempDirectory("season");check(SceneRegistry.season(data,"auto").equals("auto"),"by the calendar");
        java.nio.file.Files.writeString(data.resolve("events.json"),"{\"newYear\":\"on\"}");check(SceneRegistry.season(data,"auto").equals("on")&&SceneRegistry.season(data,"off").equals("off"),"choice of an admin, server settings first");
        var tree=new SceneRegistry.Definition(5,"tree","","",null);var digit=new SceneRegistry.Definition(6,"digit","","",null);
        var target=new SceneRegistry.Manifest("test",Map.of(5,tree,6,digit),Map.of("tree",tree,"digit",digit),"0");
        UUID plain=UUID.randomUUID(),old=UUID.randomUUID(),taken=UUID.randomUUID(),year=UUID.randomUUID(),pumpkin=UUID.randomUUID(),fresh=UUID.randomUUID();
        String set="c\tdecor/autumn\n-\t"+hex(taken)+"\nn\t"+hex(year)+"\t7\n+\ttree\t-3\t4\t"+hex(fresh)+"\t"+HexFormat.of().formatHex(frame(0,fresh,"decor/new_year26/ru",0))
            +"\n+\ttree\t-3\t4\t"+hex(old)+"\t"+HexFormat.of().formatHex(frame(0,old,"decor/new_year26/ru",0))+"\n+\tunknown\t-3\t4\t"+hex(fresh)+"\t00\n";
        var captured=List.of(frame(5,plain,"",0),frame(5,old,"decor/new_year26/ru",0),frame(5,taken,"decor/new_year26/ru",0),frame(6,year,"decor/new_year26/ru",6),frame(5,pumpkin,"decor/autumn",0));
        var winter=SeasonDecor.read(new ByteArrayInputStream(set.getBytes(StandardCharsets.UTF_8)),true,target,(record,definition)->record);
        var kept=winter.captured(captured);
        check(ids(kept).equals(Set.of(plain,year)),"left out");
        byte[] last=kept.get(1);check(last[last.length-9]==7&&captured.get(3)[last.length-9]==6,"digit of the year");
        var full=winter.with(-3,4,kept);check(ids(full).equals(Set.of(plain,year,fresh,old))&&full.get(2)[1]==5,"added with the id of the game");
        check(winter.with(-3,5,kept)==kept,"other chunk");
        var summer=SeasonDecor.read(new ByteArrayInputStream(set.getBytes(StandardCharsets.UTF_8)),false,target,(record,definition)->record);
        check(ids(summer.with(-3,4,summer.captured(captured))).equals(Set.of(plain)),"nothing outside the season");
        check(SeasonDecor.NONE.captured(captured)==captured,"no set");
        System.out.println("Season decor tests passed");
    }
}
