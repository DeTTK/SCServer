package szserver.net;

import java.nio.file.*;
import java.util.*;
import szserver.client.GameplayPacketAliases;

public final class KnockdownTests {
    private static int checks;
    private static void check(boolean ok,String what){checks++;if(!ok)throw new AssertionError(what);}
    private static final UUID FRIEND=new UUID(1,2),OTHER=new UUID(3,4);
    private static final Knockdown.Blow BLOW=new Knockdown.Blow(DeathSource.BULLET,"Враг","bandit",null);
    private static Knockdown fallen(long now){var k=new Knockdown(Knockdown.Rules.DEFAULT);k.fall(BLOW,now);return k;}
    public static void main(String[] args)throws Exception{
        rules(Path.of(args[0]));causes();lifting();injector();help();waiting();packets();
        System.out.println("KnockdownTests: "+checks+" checks passed");
    }
    private static void rules(Path dir)throws Exception{
        Path root=Files.createTempDirectory(dir,"knock"),file=root.resolve("assets/stalker/revive.json");Files.createDirectories(file.getParent());
        check(Knockdown.Rules.load(root).equals(Knockdown.Rules.DEFAULT),"no file");
        Files.writeString(file,"{\"reviveCooldown\":\"PT1M\",\"reviveTime\":\"PT2S\",\"deathTime\":\"PT1M30S\",\"assistedRevivePostHealth\":0.4,\"aiKnockedOutAttackRange\":7.0}");
        var r=Knockdown.Rules.load(root);
        check(r.cooldown()==60_000&&r.lift()==2_000&&r.death()==90_000&&r.liftedHealth()==.4&&r.enemyRange()==7&&r.helpTime()==30_000,"values of the file");
    }
    private static void causes(){
        var k=new Knockdown(Knockdown.Rules.DEFAULT);
        for(var c:List.of(DeathSource.BULLET,DeathSource.EXPLOSION,DeathSource.MINE,DeathSource.ZOMBIE))check(k.possible(c,false,0),c.key());
        check(!k.possible(DeathSource.BULLET,true,0),"head shot");
        check(!k.possible(DeathSource.BULLET.lethal(true),false,0)&&k.possible(DeathSource.BULLET.lethal(false),false,0),"lethal shot");
        check(!k.possible(DeathSource.EJECTION,false,0)&&!k.possible(DeathSource.NATURAL,false,0)&&!k.possible(null,false,0),"emission, giving up");
        check(DeathSource.BULLET.lethal(true).key().equals(DeathSource.BULLET.key())&&DeathSource.BULLET.lethal(true).category()==DeathSource.BULLET.category(),"same report");
    }
    private static void lifting(){
        var k=fallen(1000);check(k.down()&&k.deathAt()==151_000&&!k.over(150_999)&&k.over(151_000),"time until death");
        check(!k.possible(DeathSource.BULLET,false,2000),"already down");
        check(k.lift(FRIEND,"Друг",2000)&&!k.lift(OTHER,"Другой",2100)&&k.lifter().equals(FRIEND),"one helper");
        check(!k.lifted(6999)&&k.lifted(7000)&&!k.released(6000)&&k.released(6700),"five seconds");
        k.drop();check(k.down()&&k.lifter()==null&&k.lift(OTHER,"Другой",8000)&&!k.lifted(12_000),"starts again after letting go");
        check(!k.released(k.deathAt())&&!k.lifted(k.deathAt()),"no revive at death deadline");
        k.up(13_000);check(!k.down()&&!k.over(999_999)&&k.lifter()==null,"up");
    }
    private static void injector(){
        var k=fallen(0);check(!k.itemReady(9000)&&k.item(1000)&&!k.item(1100)&&!k.itemReady(4000)&&k.itemReady(5000),"four seconds");
        check(!k.lift(FRIEND,"Друг",2000),"not both at once");
        check(k.itemStop()&&!k.itemStop()&&k.lift(FRIEND,"Друг",2000)&&!k.item(2100),"stopped");
        check(!new Knockdown(Knockdown.Rules.DEFAULT).item(0),"only while down");
    }
    private static void help(){
        var k=fallen(0);check(k.help(1000)&&!k.help(60_000)&&k.help(61_000),"30 s shown, 30 s pause");
        check(!new Knockdown(Knockdown.Rules.DEFAULT).help(0),"only while down");
    }
    private static void waiting(){
        var k=fallen(0);check(!k.rested(),"a base does not lift");k.up(10_000);
        check(!k.possible(DeathSource.BULLET,false,609_999)&&k.possible(DeathSource.BULLET,false,610_000),"ten minutes");
        var next=new Knockdown(Knockdown.Rules.DEFAULT);
        next.restoreCooldown(k.liftedAt(),500_000);
        check(!next.possible(DeathSource.BULLET,false,609_999)&&next.possible(DeathSource.BULLET,false,610_000),"reconnect preserves original deadline");
        check(next.rested()&&next.liftedAt()==0,"base clears restored cooldown");
        check(k.rested()&&!k.rested()&&k.possible(DeathSource.BULLET,false,11_000),"base ends the wait");
        k.fall(BLOW,20_000);check(k.dead()&&!k.dead()&&k.possible(DeathSource.BULLET,false,20_001),"death ends the wait");
    }
    private static void packets(){
        var k=fallen(5);k.lift(FRIEND,"Друг",7);var a=k.attributes();
        check(a.get(175)[0]==1&&a.get(177).length==2+"Друг".getBytes(java.nio.charset.StandardCharsets.UTF_8).length&&java.nio.ByteBuffer.wrap(a.get(178)).getLong()==5000&&java.nio.ByteBuffer.wrap(a.get(179)).getLong()==7,"being lifted");
        k.drop();a=k.attributes();check(a.containsKey(177)&&a.get(177)==null&&a.containsKey(179)&&a.get(179)==null&&a.get(180)!=null,"cancelled = no value");
        k.dead();a=k.attributes();check(a.get(175)[0]==0&&a.get(180)==null&&a.get(181)==null&&a.get(182)==null&&a.get(186)==null,"nothing left");
        check(Knockdown.items(16427,2).get(184)!=null&&Knockdown.items(0,0).get(184)==null,"injector");
        for(var e:Knockdown.REQUESTS.entrySet())check(GameplayPacketAliases.registered(e.getKey())==e.getValue(),"packet "+e.getValue());
        for(int id:Knockdown.REQUESTS.values())check(Knockdown.request(id)&&!Knockdown.refused(id),"request "+id);
        check(Knockdown.refused(271)&&Knockdown.refused(1583)&&!Knockdown.refused(1345),"refused while down");
        // The Rust client gets the same values under its own numbers.
        for(int id:k.attributes().keySet())check(RustEntities.attributeId(id)==id+4,"attribute "+id);
    }
    private KnockdownTests(){}
}
