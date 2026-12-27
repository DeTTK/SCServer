package szserver.net;

import com.google.gson.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.*;

/** Recorded talk of base NPCs with subtitles: conversations of two (scenes) and single lines (solo). The texts are in the client. */
final class BarScenes{
    record Step(int speaker,String sound,int length,boolean text){}
    record Scene(List<String> who,List<Step> steps){}
    record Line(String sound,int length){}
    record Solo(String name,double[] at,List<Line> lines){
        boolean fits(BaseSounds.Speaker s){return s.name()!=null&&s.name().startsWith(name)&&(at==null||Math.abs(s.x()-at[0])<1&&Math.abs(s.y()-at[1])<2&&Math.abs(s.z()-at[2])<1);}
    }
    static final int GAP=400;static final double TOGETHER=8;
    /** Range of voice and subtitles in blocks. Checked here, the Java client shows every text it gets. */
    static final double HEARD=12;static final float READ=7;
    final List<Scene> scenes=new ArrayList<>();final List<Solo> solos=new ArrayList<>();private String sounds="",subtitles="",error="";
    private final List<Integer> deck=new ArrayList<>();private final Map<String,List<Line>> lines=new HashMap<>();
    private Scene playing;private int at;private long due,nextScene,started,said;private String lastSubtitle="";

    static BarScenes load(){
        var out=new BarScenes();
        try(var in=BarScenes.class.getResourceAsStream("/szserver/net/bar-scenes.json")){
            if(in==null){out.error="missing";return out;}
            var root=JsonParser.parseString(new String(in.readAllBytes(),StandardCharsets.UTF_8)).getAsJsonObject();out.sounds=root.get("sounds").getAsString();out.subtitles=root.get("subtitles").getAsString();
            for(var e:root.getAsJsonArray("scenes")){var who=new ArrayList<String>();for(var w:e.getAsJsonObject().getAsJsonArray("who"))who.add(w.getAsString());
                var steps=new ArrayList<Step>();for(var x:e.getAsJsonObject().getAsJsonArray("steps")){var a=x.getAsJsonArray();steps.add(new Step(a.get(0).getAsInt(),a.get(1).getAsString(),a.get(2).getAsInt(),a.get(3).getAsBoolean()));}
                for(var s:steps)if(s.speaker()<0||s.speaker()>=who.size()||s.length()<1)throw new IllegalArgumentException("scene step "+s.sound());
                out.scenes.add(new Scene(List.copyOf(who),List.copyOf(steps)));}
            for(var e:root.getAsJsonArray("solo")){var o=e.getAsJsonObject();double[] at=null;if(o.has("at")){var p=o.getAsJsonArray("at");at=new double[]{p.get(0).getAsDouble(),p.get(1).getAsDouble(),p.get(2).getAsDouble()};}
                var list=new ArrayList<Line>();for(var x:o.getAsJsonArray("lines"))list.add(new Line(x.getAsJsonArray().get(0).getAsString(),x.getAsJsonArray().get(1).getAsInt()));out.solos.add(new Solo(o.get("name").getAsString(),at,List.copyOf(list)));}
        }catch(Exception invalid){out.scenes.clear();out.solos.clear();out.error=String.valueOf(invalid.getMessage());}
        return out;
    }
    /** Text above an NPC from a subtitle file of the client, seen up to range metres away. */
    static byte[] subtitle(int entity,String file,float range){return Wire.dynamic(BaseSounds.SUBTITLE_CLASS,Wire.bytes(o->{o.writeInt(entity);o.writeUTF(file);o.writeFloat(range);}));}
    private void say(BaseSounds.Speaker s,String sound,boolean text,Collection<?> to,ToDoubleBiFunction<Object,BaseSounds.Speaker> away,BiConsumer<Object,byte[]> send,float volume){
        byte[] voice=BaseSounds.bark(s.entity(),sounds+sound,volume,1),words=text?subtitle(s.entity(),subtitles+sound+".srt",READ):null;said++;lastSubtitle=text?sound:lastSubtitle;
        for(Object player:to){double d=away.applyAsDouble(player,s);if(d>HEARD)continue;send.accept(player,voice);if(words!=null&&d<=READ)send.accept(player,words);}
    }
    /** The two of a scene when they are next to each other, else null. */
    private static List<BaseSounds.Speaker> cast(Scene scene,Collection<BaseSounds.Speaker> all){
        var out=new ArrayList<BaseSounds.Speaker>();
        for(String name:scene.who()){var found=all.stream().filter(s->name.equals(s.name())&&(out.isEmpty()||Math.hypot(s.x()-out.get(0).x(),s.z()-out.get(0).z())<=TOGETHER)).findFirst();if(found.isEmpty())return null;out.add(found.get());}
        return out;
    }
    /** Plays the next step when it is due. Returns the time of the following step while a scene runs, else 0. */
    long tick(Collection<BaseSounds.Speaker> all,ToDoubleBiFunction<Object,BaseSounds.Speaker> away,Collection<?> players,BiConsumer<Object,Long> quiet,BiConsumer<Object,byte[]> send,float volume,long now,long pauseMin,long pauseMax){
        if(scenes.isEmpty()||playing!=null&&now<due)return playing==null?0:due;
        if(playing!=null&&at>=playing.steps().size()){playing=null;nextScene=now+ThreadLocalRandom.current().nextLong(pauseMin,pauseMax+1);return 0;}
        if(playing==null&&nextScene!=0&&now<nextScene)return 0;
        var scene=playing;if(scene==null){if(deck.isEmpty()){for(int i=0;i<scenes.size();i++)deck.add(i);Collections.shuffle(deck);}scene=scenes.get(deck.get(0));}
        var cast=cast(scene,all);if(cast==null){playing=null;return 0;}
        var near=new ArrayList<Object>();for(Object p:players)if(cast.stream().anyMatch(s->away.applyAsDouble(p,s)<=HEARD))near.add(p);
        if(near.isEmpty()){playing=null;nextScene=0;return 0;}
        if(playing==null){if(nextScene==0){nextScene=now+4000;return 0;}playing=scene;at=0;deck.remove(0);started++;}
        var step=scene.steps().get(at++);say(cast.get(step.speaker()),step.sound(),step.text(),near,away,send,volume);due=now+step.length()+GAP;
        for(Object p:near)quiet.accept(p,(long)step.length()+GAP+1500);return due;
    }
    /** Part of a conversation, so no idle lines. */
    boolean actor(BaseSounds.Speaker s){return s.name()!=null&&scenes.stream().anyMatch(x->x.who().contains(s.name()));}
    /** A single line with subtitles; false when this NPC has none. */
    boolean solo(BaseSounds.Speaker s,Collection<?> near,ToDoubleBiFunction<Object,BaseSounds.Speaker> away,BiConsumer<Object,Long> quiet,BiConsumer<Object,byte[]> send,float volume){
        Solo own=null;for(var x:solos)if(x.fits(s)){own=x;break;}if(own==null||own.lines().isEmpty())return false;if(near.stream().noneMatch(p->away.applyAsDouble(p,s)<=HEARD))return true;
        var left=lines.computeIfAbsent(s.id(),k->new ArrayList<>());if(left.isEmpty()){left.addAll(own.lines());Collections.shuffle(left);}
        var line=left.remove(0);say(s,line.sound(),true,near,away,send,volume);for(Object p:near)quiet.accept(p,(long)line.length()+1500);return true;
    }
    /** A player talks to one of them: the conversation stops. */
    void interrupt(BaseSounds.Speaker s,long until){if(playing!=null&&s.name()!=null&&playing.who().contains(s.name())){playing=null;nextScene=until;}}
    Map<String,Object> status(){return Map.of("error",error,"scenes",scenes.size(),"solo",solos.size(),"started",started,"said",said,"running",playing!=null,"last",lastSubtitle);}
}
