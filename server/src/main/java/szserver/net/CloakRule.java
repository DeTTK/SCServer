package szserver.net;

/** When a bloodsucker is invisible. The distances are our choice. */
final class CloakRule{
    static final double HIDE=9,SHOW=5,RUNNING=3.2,STANDING=.5;
    static boolean next(boolean hidden,double speed,double nearest){return hidden?speed>=STANDING&&nearest>SHOW:speed>=RUNNING&&nearest>HIDE;}
    private CloakRule(){}
}
