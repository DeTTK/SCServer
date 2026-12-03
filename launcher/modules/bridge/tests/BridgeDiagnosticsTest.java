package bscp.next;
import com.google.gson.JsonParser;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.Arrays;

public final class BridgeDiagnosticsTest {
    static final class Counted extends ByteArrayOutputStream {
        int bulk,single;
        @Override public synchronized void write(int value){single++;super.write(value);}
        @Override public synchronized void write(byte[] bytes,int start,int count){bulk++;super.write(bytes,start,count);}
    }
    public static void main(String[] args)throws Exception {
        Bridge.output=Path.of(args[0]);Files.createDirectories(Bridge.output);
        Bridge.slowWorldTicks=0;Bridge.worldTicks=0;Bridge.slowFrames=0;
        Bridge.lastWorldTick=System.nanoTime()-250_000_000L;Bridge.tick();
        if(Bridge.worldTicks!=1||Bridge.slowWorldTicks!=1)throw new AssertionError("short server pause was lost");
        if(!Bridge.delayed(0,0,0,0,0))throw new AssertionError("short pause did not request diagnostics");
        if(Bridge.delayed(0,0,0,0,1))throw new AssertionError("old pause repeatedly reported");
        if(Bridge.incidentDue(32_000_000_000L,1_000_000_000L))throw new AssertionError("expensive profiling recursively retriggered");
        if(!Bridge.incidentDue(301_000_000_000L,1_000_000_000L)||!Bridge.incidentDue(1,0))throw new AssertionError("fresh incident was suppressed");
        var metrics=JsonParser.parseString(Bridge.metrics()).getAsJsonObject();
        if(metrics.get("worldTicks").getAsLong()!=1||!metrics.has("cpuTimeNanos")||!metrics.has("droppedDiagnostics"))throw new AssertionError("incomplete metrics");
        if(metrics.get("systemTotalBytes").getAsLong()<=0||metrics.get("systemAvailableBytes").getAsLong()<0)throw new AssertionError("missing operating-system memory context");
        var frames=new Bridge.RecentFrames();long now=System.nanoTime();frames.add(now-15_000_000_000L,900_000_000L);frames.add(now,16_000_000L);frames.add(now,20_000_000L);
        var recent=JsonParser.parseString("{"+frames.json()+"}").getAsJsonObject();
        if(recent.get("recentMaxFrameMs").getAsDouble()!=20||recent.get("frameP95UpperMs").getAsDouble()!=33.34||recent.get("recentFps").getAsDouble()!=.2)throw new AssertionError("expired frame pause contaminated recent metrics");
        Counted original=new Counted();var output=new Bridge.ConsoleLog(new PrintStream(original,false,StandardCharsets.UTF_8),"diagnostic-test");
        byte[] text=("Unicode: Привет\n"+"token"+"="+"private-value\n").getBytes(StandardCharsets.UTF_8);
        output.write(text,0,text.length);
        if(!Arrays.equals(text,original.toByteArray())||original.bulk!=1||original.single!=0)throw new AssertionError("console bulk output was altered or split into single-byte writes");
        if(Files.readString(Bridge.output.resolve("bridge.jsonl")).contains("private-value"))throw new AssertionError("secret leaked into diagnostic history");
        var session=Bridge.output.toAbsolutePath().resolve("Профиль игрока").resolve("test-session");
        Path temp=Files.createDirectories(session.resolve("temp"));
        Path properties=Files.writeString(session.resolve("agent.properties"),"kind=client\n");
        for(String argument:new String[]{properties.toString(),
                Bridge.output.toAbsolutePath().resolve("Ãåéìåð").resolve("test-session/agent.propertie").toString(),
                Bridge.output.toAbsolutePath().resolve("Ãåéìåð").resolve("test-session/agent.properties").toString()}){
            try(var input=Bridge.openConfiguration(argument,temp.toString())){
                if(!new String(input.readAllBytes(),StandardCharsets.UTF_8).equals("kind=client\n"))
                    throw new AssertionError("wrong bridge configuration");
            }
        }
        try(var ignored=Bridge.openConfiguration(session.resolveSibling("other-session").resolve("agent.properties").toString(),temp.toString())){
            throw new AssertionError("fallback read configuration from another session");
        }catch(NoSuchFileException expected){}
        System.out.println("PASS short world pause, bounded console bulk logging, Unicode, secret redaction and CPU counters");
    }
}
