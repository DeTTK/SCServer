package szserver.net;

import java.util.List;
import szserver.client.*;

/** Clients that send key presses instead of their own state. */
public final class PostureTests {
    private static int checks;
    private static void check(boolean ok,String what){checks++;if(!ok)throw new AssertionError(what);}
    private static final int JUMP=1<<1,CROUCH=1<<2,HELD=1<<3,LIE=1<<4,TOGGLE=1<<7;
    private static ClientPackets.Input input(int tick,double[] at,int flags)throws Exception{
        return new ClientPackets.Input(tick,at,null,null,false,0,0,0,0,List.of(),null,NativeBlockPackets.parse(new byte[0]),null,PlayerAnimationPackets.motion(new byte[0],0),true,flags,List.of());
    }
    private static int next(PlayerPosture p,int tick,int flags)throws Exception{p.input(input(tick,null,flags),true,0);return p.locomotion();}
    public static void main(String[] args)throws Exception{
        lying();crouching();down();sitting();landing();
        System.out.println("PostureTests: "+checks+" checks passed");
    }
    private static void lying()throws Exception{
        var p=new PlayerPosture();check(next(p,99,0)==0&&next(p,100,LIE)==7&&next(p,101,LIE)==7&&next(p,130,0)==7,"stays lying");
        check(p.previous()==0,"came from standing");
        check(next(p,140,LIE)==0&&next(p,141,0)==0,"same key stands up");
        check(next(p,160,LIE)==7&&next(p,180,JUMP)==0,"jump stands up");
        check(next(p,200,LIE)==7&&next(p,220,CROUCH|HELD)==1&&next(p,221,HELD)==1&&next(p,222,0)==0,"to crouching");
        next(p,300,LIE);for(int i=0;i<12;i++)p.input(input(301+i,null,0),true,5);check(p.locomotion()==0,"runs, so he is not lying");
    }
    private static void crouching()throws Exception{
        var p=new PlayerPosture();check(next(p,1,CROUCH|HELD)==1&&next(p,2,HELD)==1&&next(p,3,0)==0,"key held");
        check(next(p,4,TOGGLE|CROUCH|HELD)==1&&next(p,5,TOGGLE)==1&&next(p,6,TOGGLE|CROUCH|HELD)==0&&next(p,7,TOGGLE)==0,"key switches");
    }
    private static void down()throws Exception{
        var p=new PlayerPosture();p.set(9,0);check(next(p,1,JUMP)==9&&next(p,2,LIE)==9&&next(p,3,0)==9&&PlayerPosture.height(9)<.6,"down until somebody helps");
        p.set(7,9);check(next(p,30,0)==7&&next(p,31,LIE)==0,"lying after that");
    }
    private static void sitting()throws Exception{
        var p=new PlayerPosture();next(p,1,0);p.input(sit(2,"sit"),true,0);check(p.locomotion()==11,"sits down");
        check(next(p,3,0)==11&&next(p,4,JUMP)==11,"sits until the client stands up");p.input(sit(5,"sit_destruct"),true,0);check(p.locomotion()==0,"stands up");
    }
    private static ClientPackets.Input sit(int tick,String action)throws Exception{
        return new ClientPackets.Input(tick,null,null,null,false,0,0,0,0,List.of(),null,NativeBlockPackets.parse(new byte[0]),null,PlayerAnimationPackets.motion(new byte[0],0),true,0,List.of(action));
    }
    private static void landing()throws Exception{
        var m=new PlayerMotion();double y=10;m.input(input(1,new double[]{0,y,0},0),true);check(m.ground(),"standing");
        m.input(input(2,new double[]{0,y+=.4,0},JUMP),true);check(!m.ground(),"jumped");
        for(double step:new double[]{.33,.25,.17,.08,0,-.08,-.17,-.25,-.33,-.4})m.input(input(++tick,new double[]{0,y+=step,0},0),true);
        check(!m.ground(),"in the air, also at the highest point");
        for(int i=0;i<3;i++)m.input(input(++tick,new double[]{.1*i,y,0},0),true);check(m.ground(),"walks on");
        m.input(input(++tick,new double[]{0,y+.4,0},JUMP),true);for(int i=0;i<3;i++)m.input(input(++tick,null,0),false);check(m.ground(),"stands still");
    }
    private static int tick=2;
    private PostureTests(){}
}
