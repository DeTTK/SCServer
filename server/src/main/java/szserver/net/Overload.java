package szserver.net;

/** The four levels of overload, numbers from the game's handbook (stats, "Стадии перегруза"). */
enum Overload{
    NONE(0,1,1),LIGHT(.75f,.85f,3),MEDIUM(.833f,.70f,4),HARD(.916f,.55f,5),MAXIMUM(1,.40f,5);
    /** Share of the maximum weight where the level begins, speed left, stamina use. */
    final float from,speed,drain;
    Overload(float from,float speed,float drain){this.from=from;this.speed=speed;this.drain=drain;}
    static Overload of(float carried,float limit){
        if(!(limit>0))return NONE;var level=NONE;for(var l:values())if(l!=NONE&&(l==LIGHT?carried/limit>l.from:carried/limit>=l.from))level=l;return level;
    }
    boolean mayRun(){return this!=MAXIMUM;}
}
