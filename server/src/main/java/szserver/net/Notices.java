package szserver.net;

import com.google.gson.JsonObject;

/** HUD toasts: chat "/notify [@player] title [| text]" and admin HTTP POST /notify. */
public final class Notices {
    public static final int MAX_TITLE=96,MAX_TEXT=512;
    /** stalker:textures/gui/notification/<id>.svg */
    public static final java.util.Set<String> ICONS=java.util.Set.of("generic","ejection","outpost","handbook","clock","mail",
        "achievement","snowflake","incident","servers","tech","chronofaults_notification","quest_white","clans","party","friends",
        "exchange","daily_rewards","gift","session_modes","auction");
    /** Shown for 10 s, at most 3 at a time; color = 0xRRGGBB of icon and title, 0 = default. */
    public record Notice(String title,String message,String icon,String sound,int color){
        public Notice{
            title=clean(title,MAX_TITLE);message=message==null?"":clean(message,MAX_TEXT);
            if(title.isEmpty())throw new IllegalArgumentException("Нужен заголовок уведомления.");
            icon=optional(icon);sound=optional(sound);
            if(icon!=null&&!ICONS.contains(icon))throw new IllegalArgumentException("Неизвестная иконка: "+icon+". Есть: "+String.join(", ",new java.util.TreeSet<>(ICONS)));
            if(sound!=null&&!sound.matches("(\\$.)?[a-z0-9_]+:[a-z0-9_./-]+"))throw new IllegalArgumentException("notify_sound_format (domain:path)");
            if(color<0||color>0xFFFFFF)throw new IllegalArgumentException("notify_color_range");
        }
        public Notice(String title,String message){this(title,message,null,null,0);}
    }
    public record Request(String player,Notice notice){}

    static Request parse(String text){
        String rest=text.trim();int space=rest.indexOf(' ');
        if(space<0)throw new IllegalArgumentException("/notify [@игрок] <заголовок> [| текст]");
        rest=rest.substring(space+1).trim();String player=null;
        if(rest.startsWith("@")){
            int end=rest.indexOf(' ');if(end<0)throw new IllegalArgumentException("/notify @игрок <заголовок> [| текст]");
            player=rest.substring(1,end);rest=rest.substring(end+1).trim();
            if(player.isEmpty()||player.equalsIgnoreCase("all"))player=null;
        }
        int bar=rest.indexOf('|');
        String title=bar<0?rest:rest.substring(0,bar),message=bar<0?"":rest.substring(bar+1);
        return new Request(player,new Notice(title.trim(),message.trim()));
    }

    public static Request fromJson(JsonObject body){
        for(String key:body.keySet())if(!java.util.Set.of("title","message","player","icon","sound","color").contains(key))
            throw new IllegalArgumentException("notify_unknown_field_"+key);
        String player=text(body,"player");if(player!=null&&player.isBlank())player=null;
        String color=text(body,"color");int rgb=0;
        if(color!=null){if(!color.matches("#?[0-9a-fA-F]{6}"))throw new IllegalArgumentException("notify_color_format (#RRGGBB)");rgb=Integer.parseInt(color.replace("#",""),16);}
        return new Request(player,new Notice(text(body,"title"),text(body,"message"),text(body,"icon"),text(body,"sound"),rgb));
    }

    private static String text(JsonObject body,String key){
        if(!body.has(key)||body.get(key).isJsonNull())return null;
        if(!body.get(key).isJsonPrimitive()||!body.getAsJsonPrimitive(key).isString())throw new IllegalArgumentException("notify_"+key+"_must_be_string");
        return body.get(key).getAsString();
    }
    private static String optional(String value){if(value==null||value.isBlank())return null;return clean(value,128);}
    private static String clean(String value,int max){
        if(value==null)return "";
        String text=value.replaceAll("[\\x00-\\x08\\x0B-\\x1F\\x7F]","").trim();
        return text.length()>max?text.substring(0,max):text;
    }
    private Notices(){}
}
