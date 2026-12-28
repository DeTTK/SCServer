package szserver.net;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArraySet;

/** Texts of the installed game by the name of their language entry, or of their subtitle file ("customnpcs:... .srt"). */
final class GameTexts {
    private static final Set<Path> FILES=new CopyOnWriteArraySet<>();
    private GameTexts(){}
    static void add(Path file){FILES.add(file.toAbsolutePath().normalize());}
    static Map<String,String> read(Set<String> names){return read(FILES,names);}
    static Map<String,String> read(Collection<Path> files,Set<String> names){
        var out=new HashMap<String,String>();if(names.isEmpty())return out;
        for(Path file:files)try(var lines=Files.newBufferedReader(file,StandardCharsets.UTF_8)){
            for(String line;(line=lines.readLine())!=null;){
                int cut=line.indexOf('=');if(cut<1)continue;String name=line.substring(0,cut).strip();if(!names.contains(name))continue;
                String text=plain(line.substring(cut+1));if(!text.isEmpty())out.put(name,text);
            }
        }catch(IOException unreadable){System.err.println("game_texts "+file+": "+unreadable.getMessage());}
        for(String name:names)if(name.endsWith(".srt")&&name.indexOf(':')>0)for(Path file:files){ // file = <assets>/<part>/lang/ru.lang
            Path all=file.resolveSibling("../../_localized/ru").normalize(),subtitle=all.resolve(name.replace(':','/')).normalize();if(!subtitle.startsWith(all)||!Files.isRegularFile(subtitle))continue;
            try{String text=spoken(Files.readString(subtitle,StandardCharsets.UTF_8));if(!text.isEmpty()){out.put(name,text);break;}}catch(IOException unreadable){System.err.println("game_texts "+subtitle+": "+unreadable.getMessage());}
        }
        return out;
    }
    /** The words of a subtitle file, without numbers and times. */
    static String spoken(String srt){
        var words=new StringJoiner(" ");for(String line:srt.replace("\ufeff","").split("\\R")){line=line.strip();if(!line.isEmpty()&&!line.contains("-->")&&!line.matches("\\d+"))words.add(line);}
        return plain(words.toString());
    }
    /** Without colour codes and with real line breaks. */
    static String plain(String text){return text.replace("\\n","\n").replaceAll("\u00a7.","").replaceAll("\n/ ?","\n").strip();}
}
