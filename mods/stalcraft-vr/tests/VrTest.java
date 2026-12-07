package vr;
import static vr.Math3.*;

public final class VrTest {
    private static void check(boolean value,String message){if(!value)throw new AssertionError(message);}
    private static void near(double a,double b){check(Math.abs(a-b)<1e-5,a+" != "+b);}
    private static Tracking.Hand hand(Pose p,float trigger,float squeeze,boolean secondary){return new Tracking.Hand(p,p,true,trigger,squeeze,0,0,false,secondary,false,false);}
    private static Tracking snapshot(Tracking.Hand left,Tracking.Hand right,boolean focus){Fov f=new Fov(-.8,.8,.8,-.8);Tracking.Eye e=new Tracking.Eye(Pose.ID,f);return new Tracking(1,focus,Pose.ID,e,e,left,right);}
    public static void main(String[] args){
        check(XrResultException.headsetUnavailable(new XrResultException(org.lwjgl.openxr.XR10.XR_ERROR_FORM_FACTOR_UNAVAILABLE)), "Retry an unavailable headset without a SteamVR log");
        check(!XrResultException.headsetUnavailable(new XrResultException(-2)), "Other errors keep their diagnostics");
        check(NativeAuxTargets.scaledDimension(2,2,1280,3440)==2 && NativeAuxTargets.scaledDimension(2,2,1280,800)==2,"Fixed native scratch targets survive eye scaling");
        check(NativeAuxTargets.scaledDimension(1720,684,1280,3440)==640,"Relative render targets still scale");
        var textures=java.util.Set.of(41);
        var buffers=java.util.Set.<Integer>of();
        int colour=org.lwjgl.opengl.GL30.GL_COLOR_ATTACHMENT0, texture=org.lwjgl.opengl.GL11.GL_TEXTURE;
        check(NativeAuxTargets.unsupportedAttachment(java.util.List.of(colour,texture,41,0,0),textures,buffers)==null,"Mapped level-zero texture can scale");
        check(NativeAuxTargets.unsupportedAttachment(java.util.List.of(colour,texture,41,1,0),textures,buffers)!=null,"Framebuffer mip attachments stay at native size");
        check(NativeAuxTargets.unsupportedAttachment(java.util.List.of(colour,texture,41,0,org.lwjgl.opengl.GL13.GL_TEXTURE_CUBE_MAP_POSITIVE_X),textures,buffers)!=null,"Cube attachments stay at native size");
        VrReconnect reconnect=new VrReconnect();check(!reconnect.due(0),"Inactive VR must not start itself");reconnect.request();reconnect.disconnected(10);
        check(!reconnect.due(3_000_000_009L)&&reconnect.due(3_000_000_010L)&&!reconnect.due(3_000_000_011L),"Disconnect retries are paced and consumed once");
        reconnect.disconnected(20);reconnect.cancel();check(!reconnect.due(Long.MAX_VALUE-1),"F12 cancellation must stop retrying");
        reconnect.request();reconnect.disconnected(30);reconnect.connected();check(!reconnect.due(9_000_000_000L),"Connected session must not reconnect");
        check(XrResultException.disconnected(new RuntimeException(new XrResultException(-17)))&&XrResultException.disconnected(new XrResultException(-13)),"Recover lost instance/session");
        check(!XrResultException.disconnected(new XrResultException(-2))&&!XrResultException.disconnected(new IllegalStateException("shader")),"Do not automatically retry arbitrary rendering failures");
        String disconnected="java startup with PID=42, config=x\nReceived connect response VRInitError_Driver_WirelessHmdNotConnected. Giving up.";
        check(XrFailure.steamReason(disconnected,42).contains("Steam Link"),"Wireless error should explain reconnect");
        check(XrFailure.steamReason(disconnected,43)==null,"Do not attribute another client's error");
        check(XrFailure.steamReason(disconnected+"\njava startup with PID=43, config=x\nConnected",42)==null,"Do not reuse a historical runtime failure");
        check(XrFailure.steamReason("java startup with PID=42, config=x\nConnected",42)==null,"Do not invent a hardware failure");
        Pose transform=new Pose(new V(100,3,-50),Q.axis(new V(0,1,0),.7)),point=new Pose(new V(2,1,-4),Q.axis(new V(1,0,0),.3));
        near(transform.inverse().compose(transform.compose(point)).p().sub(point.p()).length(),0);
        float[] view=transform.view();V p=transform.p();near(view[0]*p.x()+view[4]*p.y()+view[8]*p.z()+view[12],0);
        Fov asymmetric=new Fov(-.9,.6,.7,-.8);float[] projection=asymmetric.projection(.03,500);
        // Off-axis projection must place both tangent boundaries at NDC +/-1.
        near(projection[0]*Math.tan(asymmetric.left())-projection[8],-1);near(projection[0]*Math.tan(asymmetric.right())-projection[8],1);
        V shoulder=new V(0,1.5,0),wrist=new V(.3,1.2,-.3),elbow=Math3.elbow(shoulder,wrist,new V(.5,1,0),.32,.29);
        near(elbow.sub(shoulder).length(),.32);near(wrist.sub(elbow).length(),.29);
        Ak15.Mounts m=Ak15.Mounts.DEFAULT;Ak15 gun=new Ak15(m);gun.held=true;Pose right=Pose.ID,weapon=right.compose(m.handToWeapon()),belt=new Pose(new V(-.3,-.6,0),Q.ID);
        Tracking.Hand neutral=hand(new Pose(new V(-1,0,0),Q.ID),0,0,false),main=hand(right,1,1,false);
        gun.reconcile(30,true);check(gun.update(snapshot(neutral,main,true),belt,false).fire(),"Loaded weapon fires");
        check(!gun.update(snapshot(neutral,main,false),belt,false).fire(),"Focus loss must stop firing");
        check(!gun.update(snapshot(neutral,main,true),belt,false).fire(),"Focus resume cannot fire from a still-held trigger");gun.update(snapshot(neutral,hand(right,0,1,false),true),belt,false);check(gun.update(snapshot(neutral,main,true),belt,false).fire(),"Release then press re-arms firing");
        check(!gun.update(snapshot(neutral,main,true),belt,true).fire(),"Menu must stop firing");
        gun.update(snapshot(neutral,hand(right,0,1,true),true),belt,false);check(gun.magazine==Ak15.Magazine.REMOVED,"Release removes magazine");
        check(!gun.update(snapshot(neutral,main,true),belt,false).fire(),"Removed magazine inhibits firing");
        Tracking.Hand pouch=hand(belt,1,0,false);Ak15.Result request=gun.update(snapshot(pouch,hand(right,0,1,false),true),belt,false);
        check(request.event()==Ak15.Event.REQUEST_MAGAZINE,"Trigger at belt requests ammo");check(gun.magazine==Ak15.Magazine.REMOVED,"No local free magazine");
        gun.magazineAcquired(false);check(gun.magazine==Ak15.Magazine.REMOVED,"Inventory rejection preserved");gun.magazineAcquired(true);
        Pose well=new Pose(weapon.transform(m.magazine()),Q.axis(new V(1,0,0),Math.PI/2));gun.update(snapshot(hand(well,1,0,false),hand(right,0,1,false),true),belt,false);
        check(gun.magazine==Ak15.Magazine.ALIGNING,"Proximity only previews insertion");
        Pose pushed=new Pose(well.p().add(new V(0,.05,0)),well.q());gun.update(snapshot(hand(pushed,1,0,false),hand(right,0,1,false),true),belt,false);
        check(gun.magazine==Ak15.Magazine.INSERT_PENDING,"Full seating waits for authority");gun.insertAccepted(false);check(gun.magazine==Ak15.Magazine.HELD,"Rejected insertion returns magazine");
        gun.update(snapshot(hand(well,1,0,false),hand(right,0,1,false),true),belt,false);gun.update(snapshot(hand(pushed,1,0,false),hand(right,0,1,false),true),belt,false);gun.insertAccepted(true);gun.reconcile(30,false);
        gun.update(snapshot(neutral,hand(right,0,1,false),true),belt,false);
        V bolt=weapon.transform(m.bolt());gun.update(snapshot(hand(new Pose(bolt,Q.ID),1,0,false),hand(right,0,1,false),true),belt,false);
        gun.update(snapshot(hand(new Pose(bolt.add(new V(0,0,m.boltStroke())),Q.ID),1,0,false),hand(right,0,1,false),true),belt,false);
        Ak15.Result rack=gun.update(snapshot(hand(new Pose(bolt.add(new V(0,0,m.boltStroke())),Q.ID),0,0,false),hand(right,0,1,false),true),belt,false);
        check(rack.event()==Ak15.Event.RACK,"Full bolt stroke emits rack");check(!gun.chambered,"Rack awaits native/server chamber update");
        Pose support=new Pose(weapon.transform(m.support()),Q.ID);check(gun.update(snapshot(hand(support,0,1,false),main,true),belt,false).supported(),"Nearby left grip supports rifle");
        check(gun.update(snapshot(hand(neutral.grip(),0,1,false),main,true),belt,false).supported(),"Distant hand keeps acquired support");
        check(!gun.update(snapshot(neutral,main,true),belt,false).supported(),"Grip release ends support");
        VrSpace space=new VrSpace();Pose head=new Pose(new V(.2,1.7,-.1),Q.axis(new V(0,1,0),.3)),target=new Pose(new V(25,2,-30),Q.ID);space.recenter(head,target);near(space.world(head).p().sub(target.p()).length(),0);
        V pivot=space.world(head).p();space.turn(head,Math.PI/2);near(space.world(head).p().sub(pivot).length(),0);
        Pose distant=new Pose(new V(-7560.509123456,65.71018324,-647.530954321),Q.axis(new V(0,1,0),.37));double[] precise=distant.viewDouble();V cameraPoint=distant.p();
        for(int row=0;row<3;row++)check(Math.abs(precise[row]*cameraPoint.x()+precise[4+row]*cameraPoint.y()+precise[8+row]*cameraPoint.z()+precise[12+row])<1e-9,"Native eye view preserves millimetres at distant world coordinates");
        Roomscale room=new Roomscale();long roomTime=1_000_000_000L;room.update(V.ZERO,Pose.ID,roomTime,true);room.update(V.ZERO,new Pose(new V(.08,0,0),Q.ID),roomTime+=20_000_000,true);near(room.takeRequest().length(),0);
        room.update(V.ZERO,new Pose(new V(.4,0,0),Q.ID),roomTime+=20_000_000,true);V physicalStep=room.takeRequest();near(physicalStep.x(),.072);near(room.takeRequest().length(),0);
        room.nativeMotion(new V(1,0,0));V correction=room.actorCompensation(new V(.03,.2,0));near(correction.x(),.03);near(correction.y(),0);near(room.actorCompensation(new V(2,0,0)).length(),0);near(room.actorCompensation(new V(-.03,0,0)).length(),0);room.nativeMotion(V.ZERO);near(room.actorCompensation(new V(.03,0,0)).length(),0);
        room.update(V.ZERO,new Pose(new V(.4,0,0),Q.ID),roomTime+=20_000_000,false);near(room.takeRequest().length(),0);
        room.update(V.ZERO,new Pose(new V(5,0,0),Q.ID),roomTime+=20_000_000,true);near(room.takeRequest().length(),0);room.reset();room.update(V.ZERO,new Pose(new V(.4,0,0),Q.ID),roomTime+=20_000_000,true);near(room.takeRequest().length(),0);
        ControllerIntent input=new ControllerIntent();Tracking.Hand walking=new Tracking.Hand(Pose.ID,Pose.ID,true,0,0,0,1,false,false,false,false);
        ControllerIntent.Move move=input.movement(snapshot(walking,neutral,true),Pose.ID,Q.ID,false);check(move.gait().equals("JOG"),"Forward stick requests native jog");near(move.direction(),0);
        move=input.movement(snapshot(walking,neutral,true),new Pose(V.ZERO,Q.axis(new V(0,1,0),Math.PI/2)),Q.ID,false);near(move.direction(),-90);
        check(input.movement(snapshot(walking,neutral,false),Pose.ID,Q.ID,false).gait().equals("NONE"),"Focus loss removes motion");
        check(input.movement(snapshot(walking,neutral,true),Pose.ID,Q.ID,true).gait().equals("NONE"),"Menu removes motion");
        Tracking.Hand turning=new Tracking.Hand(Pose.ID,Pose.ID,true,0,0,1,0,false,false,false,false);
        Tracking turns=snapshot(neutral,turning,true);near(input.turn(turns,false,45),-Math.PI/4);near(input.turn(turns,false,45),0);input.turn(snapshot(neutral,neutral,true),false,45);near(input.turn(turns,false,45),-Math.PI/4);
        float[] angles=GameSession.headAngles(new Pose(V.ZERO,Q.axis(new V(0,1,0),.7).mul(Q.axis(new V(1,0,0),-.3))));near(angles[0],180-Math.toDegrees(.7));near(angles[1],Math.toDegrees(.3));
        Pose panel=new Pose(new V(3,2,-5),Q.axis(new V(0,1,0),.5));Pose ray=panel.compose(new Pose(new V(0,0,1),Q.ID));SpatialMenu.Hit hit=SpatialMenu.intersect(panel,ray);check(hit!=null,"World ray intersects rotated panel");near(hit.x(),320);near(hit.y(),192);near(hit.distance(),1);
        check(SpatialMenu.intersect(panel,panel.compose(new Pose(new V(1,0,1),Q.ID)))==null,"Panel edges reject clicks");
        check(SpatialMenu.intersect(panel,panel.compose(new Pose(new V(0,0,1),Q.axis(new V(0,1,0),Math.PI))))==null,"Backwards ray rejected");
        double[] nativeHit=NativeScreen.intersect(panel,ray,1.25,.7);check(nativeHit!=null,"Native UI ray hit");near(nativeHit[0],.5);near(nativeHit[1],.5);
        check(NativeScreen.scrollDirection(.8)==1&&NativeScreen.scrollDirection(-.8)==-1&&NativeScreen.scrollDirection(.5)==0,"Native GUI wheel uses +/-1 with stick deadzone");
        SpatialMenu ui=new SpatialMenu();GameSession game=new GameSession();Tracking.Hand menuHand=hand(Pose.ID,0,0,true);ui.update(snapshot(menuHand,neutral,true),game);check(ui.open&&game.menu,"Controller opens and inhibits game");ui.update(snapshot(menuHand,neutral,true),game);check(ui.open,"Held menu button cannot flicker menu");ui.update(snapshot(neutral,neutral,false),game);check(!ui.open&&!game.menu,"Focus loss closes menu");
        Ak15.Result supported=gun.update(snapshot(hand(new Pose(support.p().add(new V(.04,0,0)),Q.ID),0,1,false),main,true),belt,false);check(supported.supported(),"Off-axis support engaged");near(supported.weapon().transform(m.handToWeapon().inverse().p()).sub(right.p()).length(),0);
        Ak15 retained=new Ak15(m);retained.held=true;retained.reconcile(19,true);Tracking wellGrip=snapshot(hand(well,1,0,false),hand(right,0,1,false),true);
        check(retained.update(wellGrip,belt,false).event()==Ak15.Event.NONE&&retained.retainedMagazine&&retained.magazine==Ak15.Magazine.UNLATCHING,"Partial unlatching must not unload server magazine");
        check(retained.leftConstrained(),"Hand binds to unlatching magazine");
        near(retained.leftWrist(wellGrip.left()).p().sub(retained.magazinePose().transform(m.magazine())).length(),0);
        check(retained.update(wellGrip,belt,false).event()==Ak15.Event.NONE,"Magazine cannot reinsert before withdrawal");
        Pose halfway=new Pose(well.p().add(new V(0,-.05,0)),well.q());retained.update(snapshot(hand(halfway,1,0,false),hand(right,0,1,false),true),belt,false);
        check(retained.magazine==Ak15.Magazine.UNLATCHING,"Partial withdrawal stays on front lug");check(Math.abs(retained.magazinePose().q().x())>.1,"AK magazine rocks around front lug");
        near(retained.leftWrist(hand(halfway,1,0,false)).p().sub(retained.magazinePose().transform(m.magazine())).length(),0);
        Pose withdrawn=new Pose(well.p().add(new V(0,-.105,0)),well.q());retained.update(snapshot(hand(withdrawn,1,0,false),hand(right,0,1,false),true),belt,false);
        check(retained.magazine==Ak15.Magazine.HELD,"Full withdrawal detaches into hand");
        near(retained.magazinePose().transform(m.magazine()).sub(ControllerHands.wrist(hand(withdrawn,1,0,false)).p()).length(),0);
        Pose approach=new Pose(withdrawn.p().add(well.p().add(new V(0,-.08,0)).sub(retained.magazinePose().transform(m.magazine()))),well.q());
        retained.update(snapshot(hand(approach,1,0,false),hand(right,0,1,false),true),belt,false);check(retained.magazine==Ak15.Magazine.ALIGNING,"Original magazine previews socket alignment");
        check(retained.update(snapshot(hand(new Pose(approach.p().add(new V(0,.08,0)),well.q()),1,0,false),hand(right,0,1,false),true),belt,false).event()==Ak15.Event.INSERT_MAGAZINE,"Push to stop seats original magazine");retained.insertAccepted(true);check(retained.serverAmmo==19,"Reinsertion creates no ammunition");
        Ak15.Result holstered=retained.update(snapshot(neutral,hand(right,1,0,false),true),belt,false);check(!retained.held&&!holstered.fire()&&holstered.event()==Ak15.Event.RELEASE_WEAPON,"Releasing grip parks and inhibits rifle");
        Pose holsterGrip=Ak15.backHolster(belt);check(retained.update(snapshot(neutral,hand(holsterGrip,0,1,false),true),belt,false).event()==Ak15.Event.GRAB_WEAPON&&retained.held,"Grip behind shoulder retrieves rifle");
        retained.recoil(.04);Ak15.Result kicked=retained.update(snapshot(neutral,hand(right,0,1,false),true),belt,false);check(kicked.weapon().forward().y()>0,"Recoil lifts rifle");check(kicked.weapon().compose(m.handToWeapon().inverse()).p().sub(right.p()).z()>.005,"Recoil kicks grip backward");near(retained.rightWrist(hand(right,0,1,false)).p().sub(right.p()).length(),kicked.weapon().compose(m.handToWeapon().inverse()).p().sub(right.p()).length());
        Ak15 holster=new Ak15(m);holster.reconcile(30,true);check(!holster.held,"Weapon starts invisible behind back");
        check(!holster.update(snapshot(neutral,main,true),belt,false).fire()&&!holster.held,"Grip in front cannot retrieve rifle");
        holster.update(snapshot(neutral,hand(right,0,0,false),true),belt,false);
        check(holster.update(snapshot(neutral,hand(Ak15.backHolster(belt),0,1,false),true),belt,false).event()==Ak15.Event.GRAB_WEAPON,"Fresh grip behind back retrieves rifle");
        Tracking.Hand physical=new Tracking.Hand(new Pose(new V(.2,1,-.3),Q.axis(new V(1,0,0),Math.PI/2)),new Pose(new V(.2,1,-.4),Q.ID),true,0,1,0,0,false,false,false,false);
        Ak15.Result aimed=holster.update(snapshot(neutral,physical,true),belt,false);near(aimed.weapon().forward().sub(new V(0,0,-1)).length(),0);
        near(aimed.weapon().compose(m.handToWeapon().inverse()).p().sub(physical.grip().p()).length(),0);
        check(!VrAudio.matchesAction("remove","weapons:ak15.ak15_reload_empty1")&&VrAudio.matchesAction("seat","weapons:ak15.ak15_reload_empty1"),"A complete reload sounds only on seating");
        check(VrAudio.matchesAction("remove","weapons:a545.a545_reload_out")&&!VrAudio.matchesAction("seat","weapons:aa12.aa12_inspect"),"Use discrete magazine cues and omit unrelated inspection sounds");
        Pose turned=new Pose(new V(8,3,-4),Q.axis(new V(0,1,0),1.2));
        check(GameSession.nearLeftTemple(turned,turned.transform(new V(-.12,0,0))),"Left temple follows headset yaw");
        check(!GameSession.nearLeftTemple(turned,turned.transform(new V(.12,0,0))),"Opposite temple cannot toggle NVG");
        check(!GameSession.nearLeftTemple(turned,turned.transform(new V(0,-.4,-.3))),"Ordinary trigger use cannot toggle NVG");
        UiRegion wide=UiRegion.full(3440,1440);
        check(wide.nativeX(1)==3439&&wide.nativeY(1)==1439,"Quest ultrawide panel retains lower right corner");
        Pose wristPose=ControllerHands.wrist(physical);near(wristPose.p().sub(physical.grip().p()).length(),0);near(wristPose.forward().sub(new V(0,0,-1)).length(),0);
        Tracking.Hand rolled=new Tracking.Hand(physical.grip().compose(new Pose(V.ZERO,Q.axis(new V(0,0,1),.9))),physical.aim(),true,0,1,0,0,false,false,false,false);
        near(ControllerHands.wrist(rolled).q().rotate(new V(0,1,0)).sub(rolled.grip().q().rotate(ControllerHands.TO_WRIST.q().rotate(new V(0,1,0)))).length(),0);
        int pistols=0;
        for(WeaponSpec profile:WeaponSpec.values())if(profile.pistol){
            pistols++;
            V anchor=new V(.03,-.08,.04);
            Ak15.Mounts pistolMount=new Ak15.Mounts(new Pose(anchor.mul(-1),Q.ID),m.support(),m.magazine(),
                m.bolt(),m.muzzle(),m.boltStroke(),m.action(),m.magazineAxis(),new Pose(anchor,profile.gripRotation));
            for(Q aim:new Q[]{Q.ID,Q.axis(new V(0,1,0),1.2).mul(Q.axis(new V(0,0,1),.7))}){
                Tracking.Hand h=new Tracking.Hand(physical.grip(),new Pose(V.ZERO,aim),true,0,1,0,0,false,false,false,false);
                Ak15 sidearm=new Ak15(pistolMount);sidearm.configure(profile);sidearm.held=true;
                Pose model=sidearm.update(snapshot(neutral,h,true),belt,false).weapon();
                near(model.forward().sub(h.aim().forward()).length(),0);
                near(model.transform(anchor).sub(h.grip().p()).length(),0);
            }
        }
        check(pistols>0,"Pistol catalogue exercised");
        System.out.println("PASS "+pistols+" pistol profiles, grip anchor and OpenXR aim");
        check(!VrAudio.matchesAction("empty","weapons:aa12.aa12_draw_first_empty")&&
            !VrAudio.matchesAction("empty","weapons:6p62.6p62_reload_drum_in_empty")&&
            VrAudio.matchesAction("empty","weapons:ak15.ak15_empty1"),"Dry-fire never plays reload or draw");
        Ak15 dropped=new Ak15(m);dropped.held=true;dropped.reconcile(7,true);
        dropped.update(wellGrip,belt,false);dropped.update(snapshot(hand(well,0,0,false),hand(right,0,1,false),true),belt,false);
        check(dropped.magazine==Ak15.Magazine.INSERTED&&dropped.serverAmmo==7,"Releasing partial extraction reseats same magazine");
        dropped.update(wellGrip,belt,false);dropped.update(snapshot(hand(withdrawn,1,0,false),hand(right,0,1,false),true),belt,false);
        check(dropped.update(snapshot(hand(withdrawn,0,0,false),hand(right,0,1,false),true),belt,false).event()==Ak15.Event.DROP_MAGAZINE,"Release drops detached magazine");
        check(dropped.magazine==Ak15.Magazine.REMOVED&&!dropped.retainedMagazine&&dropped.magazinePose()==null,"Dropped magazine frees offhand");
        check(dropped.update(snapshot(pouch,hand(right,0,1,false),true),belt,false).event()==Ak15.Event.REQUEST_MAGAZINE,"Fresh pouch trigger can request replacement");
        Ak15 constraints=new Ak15(m);constraints.held=true;
        Ak15.Result supportResult=constraints.update(snapshot(hand(support,0,1,false),hand(right,0,1,false),true),belt,false);
        Pose farSupport=new Pose(support.p().add(new V(0,0,-.5)),Q.ID);
        supportResult=constraints.update(snapshot(hand(farSupport,0,1,false),hand(right,0,1,false),true),belt,false);
        check(supportResult.supported()&&constraints.leftConstrained(),"Pavlov support stays locked despite controller reach");
        near(constraints.leftWrist(hand(farSupport,0,1,false)).p().sub(supportResult.weapon().transform(m.support())).length(),0);
        V beforeKick=supportResult.weapon().forward();constraints.recoil(.06);supportResult=constraints.update(snapshot(hand(farSupport,0,1,false),hand(right,0,1,false),true),belt,false);
        check(supportResult.weapon().forward().sub(beforeKick).length()>.02,"Two-hand solver preserves recoil impulse");near(constraints.leftWrist(hand(farSupport,0,1,false)).p().sub(supportResult.weapon().transform(m.support())).length(),0);
        Pose rolledLeft=new Pose(farSupport.p(),Q.axis(new V(0,0,1),1.1));
        Tracking.Hand leftTracked=hand(rolledLeft,0,1,false);
        constraints.update(snapshot(leftTracked,hand(right,0,1,false),true),belt,false);
        near(constraints.leftWrist(leftTracked).forward().sub(ControllerHands.wrist(leftTracked).forward()).length(),0);
        Ak15.Mounts authored=new Ak15.Mounts(m.handToWeapon(),m.support(),m.magazine(),m.bolt(),m.muzzle(),m.boltStroke(),m.action(),m.magazineAxis(),Pose.ID);
        Ak15 dominant=new Ak15(authored);dominant.held=true;
        Tracking.Hand rightTracked=new Tracking.Hand(new Pose(right.p(),Q.axis(new V(0,0,1),1.1)),right,true,0,1,0,0,false,false,false,false);
        dominant.update(snapshot(neutral,rightTracked,true),belt,false);
        near(dominant.rightWrist(rightTracked).forward().sub(ControllerHands.wrist(rightTracked).forward()).length(),0);
        near(GameSession.recoilDegrees(4.0,2),4);
        near(GameSession.recoilDegrees(Double.NaN,2),2);

        for(UiRegion viewRegion:new UiRegion[]{UiRegion.full(3440,1440),UiRegion.full(1920,1080),UiRegion.full(1080,1920),new UiRegion(40,25,1900,850)}){
            double scale=viewRegion.scaleToFit(1.12,.74);
            double width=viewRegion.width()*scale,height=viewRegion.height()*scale;
            check(width<=1.120001&&height<=.740001,"Full UI stays within the panel");
            near(width/height,(double)viewRegion.width()/viewRegion.height());
            double[] edge=NativeScreen.intersect(new Pose(new V(0,0,-1.1),Q.ID),new Pose(new V(width*.499,-height*.499,0),Q.ID),width,height);
            check(edge!=null&&viewRegion.nativeX(edge[0])>=viewRegion.x()+viewRegion.width()-4&&viewRegion.nativeY(edge[1])>=viewRegion.y()+viewRegion.height()-3,"Visible UI corner has matching pointer coordinates");
        }
        WeaponHolsters mounts=new WeaponHolsters();
        mounts.waistHeight=.22;mounts.shoulderHeight=.5;mounts.pouchHeight=-.13;
        near(mounts.pouch(belt).y(),belt.p().y()-.13);
        check("WEAPON_SECONDARY".equals(mounts.selectedZone(belt,belt.transform(new V(.43,.27,.23)))),"Nearest configured holster wins when zones overlap");
        check("WEAPON_PRIMARY".equals(mounts.selectedZone(belt,belt.transform(new V(.43,.45,.23)))),"Primary selection follows its height");
        check("WEAPON_MELEE".equals(mounts.selectedZone(belt,belt.transform(new V(.03,.42,-.17)))),"Left chest is a separate knife slot");
        Pose chest=new Pose(belt.transform(new V(.03,.42,-.17)),Q.ID);
        Pose hip=new Pose(belt.transform(new V(.43,.22,.23)),Q.ID);
        mounts.reset();
        check(mounts.update(snapshot(neutral,hand(chest,0,1,false),true),belt,false,false)==null,"No knife draw on focus restoration");
        mounts.update(snapshot(neutral,hand(hip,0,1,false),true),belt,false,true);
        check("WEAPON_MELEE".equals(mounts.update(snapshot(neutral,hand(chest,0,1,false),true),belt,false,false))
            &&mounts.enteredKnife,"Crossing into chest from another holster gives one draw and haptic");
        check(mounts.update(snapshot(neutral,hand(chest,0,1,false),true),belt,false,false)==null&&!mounts.enteredKnife,"No repeated draw or vibration");
        VrBoltGesture boltGesture=new VrBoltGesture();
        check(boltGesture.update(1,V.ZERO,true,true,Q.ID)==null,"Held A is not a new throw after tracking resumes");
        boltGesture.update(2,V.ZERO,false,true,Q.ID);
        boltGesture.update(10_000_000,V.ZERO,true,true,Q.ID);
        boltGesture.update(40_000_000,new V(0,.05,-.12),true,true,Q.ID);
        var throwIntent=boltGesture.update(70_000_000,new V(0,.1,-.24),false,true,Q.ID);
        check(throwIntent!=null&&throwIntent.strength()>.9&&throwIntent.pitch()<0,"Motion sets bolt direction and strength");
        check(throwIntent.bytes().length==16,"Fixed bolt wire size");
        boltGesture.update(80_000_000,V.ZERO,true,true,Q.ID);
        boltGesture.update(100_000_000,new V(0,0,-.8),true,false,Q.ID);
        check(boltGesture.update(130_000_000,new V(0,0,-1.2),false,true,Q.ID)==null,"Loss of focus discards an unfinished throw");
        boltGesture.update(140_000_000,V.ZERO,true,true,Q.ID);
        check(boltGesture.update(210_000_000,new V(0,0,-.005),false,true,Q.ID)==null,"Stationary click does not throw a bolt");
        near(snapshot(leftTracked,rightTracked,true).withoutLeftTrigger().right().squeeze(),rightTracked.squeeze());
        constraints.reset();
        Pose opticalLens=new Pose(new V(0,0,-.1),Q.ID);for(double power:new double[]{1,1.5,2.4,4,8}){
            OpticMath.View optics=OpticMath.view(opticalLens,.02,.02,power,Pose.ID);check(optics!=null,"Aligned scope camera exists");
            near(Math.tan(optics.fov().right()),.2/(OpticMath.magnified(power)?power:1));
            if(!OpticMath.magnified(power))near(optics.camera().p().sub(Pose.ID.p()).length(),0);
        }
        check(!OpticMath.magnified(1.5)&&OpticMath.magnified(2.4),"Optical power threshold");
        check(OpticMath.view(opticalLens,.02,.02,4,new Pose(new V(.2,0,0),Q.ID))==null,"Scope eye box rejects off-axis eye");
        OpticMath.View aligned=OpticMath.view(opticalLens,.02,.02,4,Pose.ID),offset=OpticMath.view(opticalLens,.02,.02,4,new Pose(new V(.02,0,0),Q.ID));
        check(OpticMath.recordingScore(aligned,.02,.02)>OpticMath.recordingScore(offset,.02,.02)&&OpticMath.recordingScore(offset,.02,.02)>OpticMath.recordingScore(null,.02,.02),"Recording prefers centred aiming eye over shaded or outside eye");
        Pose sight=new Pose(new V(0,0,-.2),Q.ID),leftSightEye=Pose.ID,rightSightEye=new Pose(new V(.064,0,0),Q.ID);
        check(OpticMath.recordingEye(sight,.02,.02,4,leftSightEye,rightSightEye)==0&&OpticMath.recordingEye(sight,.02,.02,4,rightSightEye,leftSightEye)==1,"Select the actual aiming eye before copying");
        check(OpticMath.recordingEye(sight,.02,.02,4,Pose.ID,Pose.ID)==1&&OpticMath.recordingEye(null,.02,.02,4,Pose.ID,Pose.ID)==1,"Equal/no-optic frames retain right-eye default");
        Pose matrixRoundtrip=new Pose(new V(2,3,-4),Q.axis(new V(1,2,3),2.1));Pose restored=OpticMath.matrix(Pose.matrix(matrixRoundtrip));near(restored.p().sub(matrixRoundtrip.p()).length(),0);check(restored.forward().sub(matrixRoundtrip.forward()).length()<1e-6,"Native scope mount matrix orientation");
        constraints.held=true;
        constraints.update(snapshot(neutral,hand(right,0,1,false),true),belt,false);
        constraints.update(snapshot(hand(new Pose(bolt,Q.ID),1,0,false),hand(right,0,1,false),true),belt,false);
        Pose pulledBolt=new Pose(bolt.add(new V(.04,.03,m.boltStroke())),Q.ID);
        Ak15.Result boltResult=constraints.update(snapshot(hand(pulledBolt,1,0,false),hand(right,0,1,false),true),belt,false);
        near(constraints.leftWrist(hand(pulledBolt,1,0,false)).p().sub(boltResult.weapon().transform(m.bolt().add(new V(0,0,boltResult.boltTravel())))).length(),0);
        check(constraints.leftConstrained(),"Bolt binds wrist to handle, not raw controller lateral drift");
        dropped.magazineAcquired(true);dropped.update(snapshot(pouch,hand(right,0,1,false),false),belt,false);
        dropped.update(snapshot(pouch,hand(right,0,1,false),true),belt,false);
        check(dropped.magazine==Ak15.Magazine.HELD,"Focus return cannot discard a still-held magazine");
        check(input.movement(snapshot(neutral,neutral,true),Pose.ID,Q.ID,false,true).crouch(),"Physical crouch uses native request");check(!input.movement(snapshot(neutral,neutral,true),Pose.ID,Q.ID,true,true).crouch(),"Menu inhibits physical crouch");
        System.out.println("PASS coordinate transforms, asymmetric stereo frustum, two-bone IK, focus gates, magazine authority, manual bolt, support grip and recenter");
        System.out.println("PASS native movement direction, focus/menu stop, snap-turn edges and pivot, HMD angles, rotated UI ray and menu button edges");
        System.out.println("PASS staged magazine withdrawal/seat/drop, no free ammo, invisible back holster, aim/grip separation, wrist basis and physical crouch gates");
    }
}
