package szserver.net;

import java.nio.file.Path;
import java.util.*;
import szserver.http.AdminHttpServer;

/** One menu window per launcher: it hears only the characters of its own account. */
public final class AdminMenuTests {
    private static void check(boolean ok,String what){if(!ok)throw new AssertionError(what);}
    private static Map<?,?> now(AdminMenu menu,long after,String login){return (Map<?,?>)menu.events(after,login).join();}
    public static void main(String[] args)throws Exception{
        check(AdminHttpServer.query("after=3&login=%D0%9A%D0%BE%D1%82").equals(Map.of("after","3","login","Кот")),"the window's request");
        check(AdminHttpServer.query((String)null).isEmpty(),"no query");
        try{AdminHttpServer.query("after=1&token=x");check(false,"unknown name");}catch(IllegalArgumentException expected){}

        UUID host=new UUID(0,1),friend=new UUID(0,2);
        int[] asked=new int[1];
        var menu=new AdminMenu(Path.of("missing.json"),Path.of("missing"),login->{asked[0]++;return login.equals("host")?Set.of(host):Set.of();});
        check(!menu.open(host,"Host"),"no window yet");
        check(now(menu,-1,"host").get("opened").equals(0L),"first answer comes at once");
        check(menu.open(host,"Host")&&!menu.open(friend,"Friend"),"a friend's key opens nothing");check(asked[0]==1,"key presses never ask for account data");
        var event=now(menu,0,"host");check(event.get("opened").equals(1L)&&event.get("player").equals("Host"),"own key: "+event);
        var waiting=menu.events((Long)event.get("seq"),"host");check(!waiting.isDone(),"waits for the next key");
        menu.openBar(friend,"Friend");check(!waiting.isDone(),"still waits");
        menu.openBar(host,"Host");check(((Map<?,?>)waiting.join()).get("bar").equals(1L),"tool bar");
        check(now(menu,-1,"").get("seq").equals(0L)&&menu.open(friend,"Friend")&&now(menu,0,"").get("player").equals("Friend"),"a window without an account hears everybody");
    }
}
