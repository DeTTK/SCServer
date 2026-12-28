package szserver.net;

import java.util.List;
import szserver.net.WorldBorder.Step;

public final class WorldBorderTests {
    private static void check(boolean ok){if(!ok)throw new AssertionError();}
    private static WorldBorder.Shape box(String name,double x0,double x1,double gap){return new WorldBorder.Shape(name,new double[]{x0,x1,x1,x0},new double[]{0,0,100,100},gap);}
    public static void main(String[] args)throws Exception{
        var border=new WorldBorder(List.of(box("a",0,100,20),box("b",130,200,20)));
        long second=1_000_000_000L;var s=new WorldBorder.State();
        check(border.step(s,500,500,true,0)==Step.NONE&&border.step(s,501,500,true,20*second)==Step.NONE); // never was inside: a base in its own place
        check(border.step(s,50,50,true,0)==Step.NONE);
        check(border.step(s,115,50,true,0)==Step.NONE); // strip between two locations
        check(border.step(s,50,95,false,0)==Step.NONE);border.step(s,50,95,true,0);
        check(border.step(s,50,110,true,second)==Step.WARN&&border.step(s,50,111,true,9*second)==Step.NONE);
        check(border.step(s,50,95,true,10*second)==Step.CLEAR&&border.step(s,50,95,true,10*second)==Step.NONE);
        check(border.step(s,50,110,true,20*second)==Step.WARN&&border.step(s,50,112,true,29*second)==Step.NONE&&border.step(s,50,112,true,30*second)==Step.DIE);
        check(border.step(s,50,112,true,31*second)==Step.NONE);
        border.step(s,50,95,true,0);check(border.step(s,50,110,true,0)==Step.WARN&&border.step(s,50,110,false,0)==Step.CLEAR); // died or admin mode
        border.step(s,50,95,true,0);border.step(s,50,110,true,0);check(border.step(s,900,900,true,second)==Step.CLEAR&&border.step(s,900,900,true,60*second)==Step.NONE); // teleported away
        check(DeathSource.BORDER.fatal());
        check(RustOutgoing.convert("PacketWorldBorderState",new byte[]{0,0,0,2}).length==94&&RustOutgoing.convert("PacketWorldBorderState",new byte[3])==null);
        System.out.println("World border: PASS");
    }
}
