package szmods.runtime;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.time.Instant;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/** Mod toasts: queued from any thread, shown on the game thread. */
final class NativeNotifications {
    private record Pending(String title,String message,String icon){}
    private static final ConcurrentLinkedQueue<Pending> queue=new ConcurrentLinkedQueue<>();
    private static final AtomicInteger size=new AtomicInteger();
    private static volatile boolean broken;

    static void offer(String title,String message,String icon){
        if(title==null||title.isBlank())throw new IllegalArgumentException("Notification title required");
        if(broken)throw new UnsupportedOperationException("HUD notification bridge unavailable");
        if(size.incrementAndGet()>32){size.decrementAndGet();return;}
        queue.add(new Pending(limit(title,96),message==null?"":limit(message,512),icon==null||icon.isBlank()?null:limit(icon,64)));
    }

    static void drain(){
        for(int n=0;n<4;n++){
            Pending next=queue.poll();if(next==null)return;size.decrementAndGet();
            try{show(next);}
            catch(ReflectiveOperationException|LinkageError|RuntimeException failure){
                broken=true;queue.clear();size.set(0);
                System.err.println("[ExternalMods] HUD notification bridge failed: "+failure);return;
            }
        }
    }

    private static void show(Pending pending)throws ReflectiveOperationException{
        Object[] pairs=pending.icon()==null
            ?new Object[]{"title",Native.TEXT.invoke(null,pending.title()),"msg",Native.TEXT.invoke(null,pending.message())}
            :new Object[]{"title",Native.TEXT.invoke(null,pending.title()),"msg",Native.TEXT.invoke(null,pending.message()),"icon_id",pending.icon()};
        Object nbt=Native.BUILD.invoke(Native.TAG.newInstance((Object)pairs));
        Instant now=Instant.now();
        Native.SHOW.invoke(null,Native.NOTIFICATION.newInstance("generic",now,now.plusSeconds(60),nbt));
    }

    private static String limit(String value,int max){return value.length()>max?value.substring(0,max):value;}

    private static final class Native {
        static final Method TEXT,BUILD,SHOW;
        static final Constructor<?> TAG,NOTIFICATION;
        static{
            try{
                Class<?> nbt=Class.forName("98008865"),notification=Class.forName("443584055"),tag=Class.forName("1989860404");
                TEXT=Class.forName("1074092844").getMethod("public",String.class);
                TAG=tag.getConstructor(Object[].class);
                BUILD=FunnelImpact.nativeMethod(tag,"return",nbt);
                NOTIFICATION=notification.getConstructor(String.class,Instant.class,Instant.class,nbt);
                SHOW=Class.forName("1337534439").getMethod("void",notification);
            }catch(ReflectiveOperationException failure){throw new ExceptionInInitializerError(failure);}
        }
    }

    private NativeNotifications(){}
}
