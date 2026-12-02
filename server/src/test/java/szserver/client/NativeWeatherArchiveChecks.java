package szserver.client;

import com.github.luben.zstd.Zstd;
import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import szserver.persistence.WeatherConfigurations;
import szserver.util.GameResources;

/** Integration test with the installed archive, a real native codec and an isolated world. */
public final class NativeWeatherArchiveChecks {
    public static void main(String[] args)throws Exception{
        Path archive=Path.of(args[0]),runtime=Path.of(args[1]),world=Files.createTempDirectory("weather-archive-world");
        Path configs=world.resolve("resources/configs");
        GameResources.mount(configs,archive,null);
        String editedHash;
        try(var store=new WeatherConfigurations(world,runtime,configs)){
            var current=store.snapshot();
            if(current.revision()!=1)throw new AssertionError("initial weather revision");
            for(String section:new String[]{"styles","regions","schedules"}){
                try(var paths=GameResources.walk(configs.resolve("assets/effects/weather/"+section))){
                    long declared=paths.filter(p->p.toString().endsWith(".json")).count();
                    if(declared!=current.counts().get(section))throw new AssertionError("weather section "+section);
                }
            }
            byte[] compressed=current.bytes();
            var doc=JsonParser.parseString(new String(Zstd.decompress(compressed,(int)Zstd.decompressedSize(compressed)),StandardCharsets.UTF_8)).getAsJsonObject();
            doc.getAsJsonArray("regions").get(0).getAsJsonObject().addProperty("name","Edited by player");
            editedHash=store.save(1,Zstd.compress(doc.toString().getBytes(StandardCharsets.UTF_8))).get().sha256();
            if(editedHash.equals(current.sha256()))throw new AssertionError("weather edit missing");
            System.out.println("PASS archive weather "+current.counts());
        }
        try(var reopened=new WeatherConfigurations(world,runtime,configs)){
            if(reopened.snapshot().revision()!=2||!editedHash.equals(reopened.snapshot().sha256()))
                throw new AssertionError("player weather edit replaced at startup");
        }
    }
}
