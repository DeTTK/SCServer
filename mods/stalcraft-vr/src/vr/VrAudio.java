package vr;
import static vr.NativeAccess.*;

/** Native mixer/output/volume; event edges are sampled once, never once per eye. */
final class VrAudio {
    private static final java.util.Properties STOCK_SOUNDS=stockSounds();
    private final java.util.function.BiConsumer<WeaponSpec,String> sink;
    private static java.util.Properties stockSounds(){
        var sounds=new java.util.Properties();
        try(var source=VrAudio.class.getResourceAsStream("/native-action-sounds.properties")){
            if(source!=null)sounds.load(source);
        }catch(java.io.IOException error){throw new java.io.UncheckedIOException(error);}
        return sounds;
    }
    VrAudio(){this(null);}
    VrAudio(java.util.function.BiConsumer<WeaponSpec,String> sink){this.sink=sink;}
    szmods.api.ModContext context;
    private boolean warned,emptyHeld;
    private double previousBolt;
    private boolean boltMoving;
    int played;
    String last;
    void play(WeaponSpec spec,String cue){
        String sound=STOCK_SOUNDS.getProperty(spec.audio+"_"+cue);
        if(sound==null)return;
        if(!matchesAction(cue,sound)){
            if(!cue.equals("seat"))return;
            sound=STOCK_SOUNDS.getProperty(spec.audio+"_remove","");
            if(!matchesAction("seat",sound))return;
        }
        if((cue.equals("bolt_release")||cue.equals("pump_forward"))&&
                sound.equals(STOCK_SOUNDS.getProperty(spec.audio+"_"+(cue.equals("bolt_release")?"bolt_pull":"pump_back"))))return;
        if(sink!=null){sink.accept(spec,cue);played++;last=sound;return;}
        try{Object mixer=call(type("1831969298"),"extends","1831969298");
            int voice=((Number)call(mixer,"new","int",sound,.75f,1f,null,false)).intValue();
            if(voice<0)throw new IllegalStateException("Sound not resolved: "+sound);
            played++;last=sound;
        }catch(Exception e){if(!warned&&context!=null){context.log("VR action audio: "+e);warned=true;}}
    }
    // Some profiles map every stage to one full reload or inspection recording.
    // Play full reloads once on seating and keep discrete authored cues where available.
    static boolean matchesAction(String cue,String stock){
        return switch(cue){
            case "remove" -> stock.contains("_out")||stock.contains("_eject");
            case "seat" -> stock.contains("_reload")&&!stock.contains("_out");
            case "bolt_pull","bolt_release","pump_back","pump_forward","charge" ->
                    stock.contains("_bolt")||stock.contains("_pump")||stock.contains("_charge");
            case "support","support_release","take","drop","impact","ui_open","ui_close" ->
                    stock.contains("_"+cue);
            case "empty" -> stock.substring(stock.lastIndexOf('.')+1).matches(".+_(dryfire|empty)[0-9]*")
                    && !stock.contains("_reload")&&!stock.contains("_draw")&&!stock.contains("_holster");
            case "open","close" -> stock.contains("_"+cue);
            default -> true;
        };
    }
    void update(WeaponSpec spec,Ak15 gun,Ak15.Result result,Ak15.Magazine before,boolean supported,Tracking tracking,boolean blocked){
        if(blocked||!tracking.focused()){emptyHeld=true;previousBolt=0;boltMoving=false;return;}
        switch(result.event()){
            case GRAB_WEAPON->play(spec,"draw");
            case RELEASE_WEAPON->play(spec,"holster");
            case REQUEST_MAGAZINE->play(spec,"take");
            case REMOVE_MAGAZINE->play(spec,"remove");
            case DROP_MAGAZINE->play(spec,"drop");
            case INSERT_MAGAZINE->play(spec,"seat");
            case OPEN_ACTION->play(spec,"open");
            case CLOSE_ACTION->play(spec,"close");
            case EMPTY_CYLINDER->play(spec,"remove");
            default->{}
        }
        // Unlatching and alignment are reversible previews. Sound the completed action once.
        if(!supported&&result.supported())play(spec,"support");
        if(supported&&!result.supported()&&result.event()==Ak15.Event.NONE)play(spec,"support_release");
        double travel=result.boltTravel();
        if(travel>.002&&!boltMoving){play(spec,spec.pump()?"pump_back":spec.holdsCharge()?"charge":"bolt_pull");boltMoving=true;}
        if(gun.boltReleased())play(spec,spec.pump()?"pump_forward":"bolt_release");
        if(travel==0)boltMoving=false;previousBolt=travel;
        boolean empty=gun.mainHand()==1&&tracking.right().trigger()>.65;
        if(empty&&!emptyHeld&&gun.held&&!result.fire()&&(!gun.chambered||gun.serverAmmo==0))play(spec,"empty");
        emptyHeld=empty;
    }
    void reset(){emptyHeld=true;previousBolt=0;boltMoving=warned=false;}
}
