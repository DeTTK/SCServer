package vr;

import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.LinkedHashSet;
import java.util.Set;

/** Translate only a fresh SteamVR error belonging to this client. */
final class XrFailure {
    static boolean missingHeadset(String message){return message.startsWith("SteamVR: шлем не подключён.")||message.startsWith("SteamVR: шлем не найден.");}
    static String message(Throwable failure,long attemptedAt){
        ProcessHandle process=ProcessHandle.current();
        Set<Path> logs=new LinkedHashSet<>();
        String runtime=System.getenv("XR_RUNTIME_JSON");
        if(runtime!=null&&!runtime.isBlank())try{
            for(Path parent=Path.of(runtime).toAbsolutePath().getParent();parent!=null;parent=parent.getParent())
                logs.add(parent.resolve("logs"));
        }catch(InvalidPathException ignored){}
        String programFiles=System.getenv("ProgramFiles(x86)");
        if(programFiles!=null)logs.add(Path.of(programFiles,"Steam","logs"));
        try(var processes=ProcessHandle.allProcesses()){
            processes.flatMap(p->p.info().command().stream()).map(Path::of)
                .filter(p->p.getFileName().toString().equalsIgnoreCase("steam.exe"))
                .map(p->p.toAbsolutePath().getParent().resolve("logs")).forEach(logs::add);
        }catch(SecurityException|InvalidPathException ignored){}
        String executable=process.info().command().orElse("java.exe");
        String name=Path.of(executable).getFileName().toString().replaceFirst("(?i)\\.exe$","");
        for(Path directory:logs){
            String reason=steamReason(directory.resolve("xrclient_"+name+".txt"),attemptedAt,process.pid());
            if(reason!=null)return reason;
        }
        return "VR: "+failure.getMessage()+". Подробности в журнале клиента.";
    }

    static String steamReason(Path log,long attemptedAt,long pid){
        try{
            if(!Files.isRegularFile(log)||Files.getLastModifiedTime(log).toMillis()<attemptedAt)return null;
            try(FileChannel file=FileChannel.open(log,StandardOpenOption.READ)){
                long size=file.size();
                ByteBuffer tail=ByteBuffer.allocate((int)Math.min(size,65536));
                file.position(size-tail.capacity());
                while(tail.hasRemaining()&&file.read(tail)>0){}
                tail.flip();
                return steamReason(StandardCharsets.UTF_8.decode(tail).toString(),pid);
            }
        }catch(java.io.IOException|SecurityException ignored){return null;}
    }
    static String steamReason(String log,long pid){
        int startup=log.lastIndexOf("startup with PID=");if(startup<0)return null;
        String latest=log.substring(startup);if(!latest.startsWith("startup with PID="+pid+","))return null;
        if(latest.contains("Received connect response VRInitError_Driver_WirelessHmdNotConnected"))
            return "SteamVR: шлем не подключён. Подключите Steam Link, затем F12.";
        if(latest.contains("Received connect response VRInitError_Init_HmdNotFound"))
            return "SteamVR: шлем не найден. Подключите шлем, затем F12.";
        return null;
    }
}
