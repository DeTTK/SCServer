"""Source-only developer build. Never reads installed game files or deploys a server."""
from pathlib import Path
import argparse,hashlib,json,os,shutil,subprocess,tempfile,time,urllib.error,urllib.request,zipfile

ROOT=Path(__file__).resolve().parents[1]
B=ROOT/'build'

def sha(path):
    h=hashlib.sha256()
    with path.open('rb') as source:
        for chunk in iter(lambda:source.read(1048576),b''):h.update(chunk)
    return h.hexdigest()

def tool(name):
    home=os.environ.get('JAVA_HOME')
    path=Path(home)/'bin'/(name+('.exe' if os.name=='nt' else '')) if home else shutil.which(name)
    if not path or not Path(path).is_file():raise SystemExit('Install JDK 17 and configure JAVA_HOME/PATH; missing '+name)
    return str(path)

def dependency_bytes(row):
    urls=[row['url']]
    prefix='https://repo.maven.apache.org/maven2/'
    if row['url'].startswith(prefix):
        suffix=row['url'][len(prefix):]
        urls+=['https://repo1.maven.org/maven2/'+suffix,
               'https://maven-central.storage-download.googleapis.com/maven2/'+suffix]
    last=None
    for attempt in range(3):
        for url in urls:
            try:
                request=urllib.request.Request(url,headers={'User-Agent':'SCServer-source-build/1'})
                with urllib.request.urlopen(request,timeout=30) as source:raw=source.read(32*1024*1024+1)
            except (urllib.error.URLError,TimeoutError) as error:
                last=error;continue
            if len(raw)>32*1024*1024 or hashlib.sha256(raw).hexdigest()!=row['sha256']:
                raise SystemExit('Dependency checksum mismatch: '+row['file'])
            return raw
        if attempt<2:time.sleep(1+attempt*2)
    raise SystemExit('Cannot download '+row['file']+': '+str(last))


def dependencies():
    directory=ROOT/'.local/deps';directory.mkdir(parents=True,exist_ok=True);result=[]
    for row in json.loads((ROOT/'dependencies.lock.json').read_text('utf8')).values():
        path=directory/row['file']
        if not path.exists():
            print('Fetching '+row['file'],flush=True)
            path.write_bytes(dependency_bytes(row))
        if sha(path)!=row['sha256']:raise SystemExit('Cached dependency differs: '+str(path))
        result.append(path)
    return result

def compile_java(name,sources,classpath=()):
    output=B/(name+'-classes')
    if output.exists():
        if not output.resolve().is_relative_to(ROOT/'build'):raise SystemExit('Refuse build output outside checkout')
        shutil.rmtree(output)
    output.mkdir(parents=True)
    args=['--release','17','-encoding','UTF-8','-proc:none','-d',str(output)]
    if classpath:args+=['-cp',os.pathsep.join(map(str,classpath))]
    args+=list(map(str,sorted(sources)))
    argfile=B/(name+'-javac.args')
    argfile.write_text('\n'.join('"'+arg.replace('\\','/').replace('"','\\"')+'"' for arg in args),'utf8')
    subprocess.run([tool('javac'),'-J-Dfile.encoding=UTF-8','@'+str(argfile)],check=True,cwd=ROOT)
    return output

def jar(name,classes,extra=(),embedded_classes=None):
    target=B/(name+'.jar')
    with zipfile.ZipFile(target,'w',zipfile.ZIP_DEFLATED) as out:
        for p in sorted(classes.rglob('*.class')):
            entry=zipfile.ZipInfo(p.relative_to(classes).as_posix(),(2020,1,1,0,0,0));entry.compress_type=zipfile.ZIP_DEFLATED;out.writestr(entry,p.read_bytes())
        for path,dest in extra:
            entry=zipfile.ZipInfo(dest,(2020,1,1,0,0,0));entry.compress_type=zipfile.ZIP_DEFLATED;out.writestr(entry,path.read_bytes())
        for name,contents in sorted((embedded_classes or {}).items()):
            entry=zipfile.ZipInfo(name,(2020,1,1,0,0,0));entry.compress_type=zipfile.ZIP_DEFLATED;out.writestr(entry,contents)
    return target

def server(private_resources=False):
    deps=dependencies();classes=compile_java('server',[*(ROOT/'server/src/main/java').rglob('*.java'),*(ROOT/'shared/player-scale/src').rglob('*.java'),*(ROOT/'shared/voice/src').rglob('*.java'),*(ROOT/'shared/item-compat/src').rglob('*.java')],deps)
    extra=[(ROOT/'launcher/crates/launcher-host/assets/tomke-relay-ca.txt','szserver/voice/broker-ca.txt')]
    weight_resource='assets/stalker/weight.txt'
    weight_file=ROOT/'server/src/main/resources'/weight_resource
    (classes/weight_resource).parent.mkdir(parents=True,exist_ok=True)
    (classes/weight_resource).write_bytes(weight_file.read_bytes())
    extra.append((weight_file,weight_resource))
    # packet name table for the Rust client
    dialect=ROOT/'server/src/main/resources/szserver/net/rust-dialect.txt'
    if dialect.is_file():extra.append((dialect,'szserver/net/rust-dialect.txt'))
    for table in sorted(dialect.parent.glob('rust-dialect-*.txt')):extra.append((table,'szserver/net/'+table.name))
    # dialog texts of the base NPCs, optional
    dialogues=ROOT/'server/src/main/resources/szserver/net/dialogues.json'
    if dialogues.is_file():(classes/'szserver/net/dialogues.json').write_bytes(dialogues.read_bytes());extra.append((dialogues,'szserver/net/dialogues.json'))
    # length of the idle animations of the base people
    clips=ROOT/'server/src/main/resources/szserver/net/npc-clips.txt'
    (classes/'szserver/net/npc-clips.txt').write_bytes(clips.read_bytes());extra.append((clips,'szserver/net/npc-clips.txt'))
    # recorded conversations in the bar, file names only
    scenes=ROOT/'server/src/main/resources/szserver/net/bar-scenes.json'
    if scenes.is_file():(classes/'szserver/net/bar-scenes.json').write_bytes(scenes.read_bytes());extra.append((scenes,'szserver/net/bar-scenes.json'))
    # dens of worlds without their own camps.json
    dens=ROOT/'server/src/main/resources/szserver/net/dens.json'
    if dens.is_file():(classes/'szserver/net/dens.json').write_bytes(dens.read_bytes());extra.append((dens,'szserver/net/dens.json'))
    # New Year decorations of the bases, optional
    decor=ROOT/'server/src/main/resources/szserver/world/decorations.txt'
    if decor.is_file():(classes/'szserver/world/decorations.txt').write_bytes(decor.read_bytes());extra.append((decor,'szserver/world/decorations.txt'))
    # New Year gifts, storm loot and deliveries, optional
    for name in ('gift-sources.json','gift-spots.txt','storm-artefacts.json','deliveries.json','storm-places.txt','storm-objects.txt'):
        part=ROOT/'server/src/main/resources/szserver/net/newyear'/name
        if part.is_file():
            (classes/'szserver/net/newyear').mkdir(parents=True,exist_ok=True)
            (classes/'szserver/net/newyear'/name).write_bytes(part.read_bytes());extra.append((part,'szserver/net/newyear/'+name))
    # places of the signals, optional
    signals=ROOT/'server/src/main/resources/szserver/net/signal-places.txt'
    if signals.is_file():(classes/'szserver/net/signal-places.txt').write_bytes(signals.read_bytes());extra.append((signals,'szserver/net/signal-places.txt'))
    # gear and rules of hostile people
    fighters=ROOT/'server/src/main/resources/szserver/net/fighters.json'
    (classes/'szserver/net/fighters.json').write_bytes(fighters.read_bytes());extra.append((fighters,'szserver/net/fighters.json'))
    # conversations of base NPCs, page by page, optional
    talks=ROOT/'server/src/main/resources/szserver/net/talks.json'
    if talks.is_file():(classes/'szserver/net/talks.json').write_bytes(talks.read_bytes());extra.append((talks,'szserver/net/talks.json'))
    # quests given by NPCs, optional
    quests=ROOT/'server/src/main/resources/szserver/net/npc-quests.json'
    if quests.is_file():(classes/'szserver/net/npc-quests.json').write_bytes(quests.read_bytes());extra.append((quests,'szserver/net/npc-quests.json'))
    if private_resources:
        for name,digest in json.loads((ROOT/'config/private-resources.lock.json').read_text('utf8')).items():
            path=ROOT/'.local/server-resources'/name
            if not path.is_file() or sha(path)!=digest:raise SystemExit('Missing or changed private resource: '+name+'; run scripts/import_private_resources.py')
            extra.append((path,name))
    # Released launchers use a fixed classpath that does not contain ASM.
    asm_name=json.loads((ROOT/'dependencies.lock.json').read_text('utf8'))['asm']['file']
    with zipfile.ZipFile(next(dep for dep in deps if dep.name==asm_name)) as asm:
        asm_classes={name:asm.read(name) for name in asm.namelist()
                     if name.startswith('org/objectweb/asm/') and name.endswith('.class')}
    jar('server',classes,extra,asm_classes);return classes,deps

def sdk():
    classes=compile_java('sdk',(ROOT/'sdk/api').rglob('*.java'));api=jar('mod-api',classes)
    example=compile_java('hello',(ROOT/'sdk/example/src').rglob('*.java'),[api])
    jar('hello-mod',example,[(ROOT/'sdk/example/stalcraft-mod.properties','stalcraft-mod.properties')])
    return api

def completion():
    api=sdk();deps=dependencies();source=ROOT/'client/command-completion'
    classes=compile_java('command-completion',(source/'src').rglob('*.java'),[api]+deps)
    jar('command-completion',classes,[(source/'stalcraft-mod.properties','stalcraft-mod.properties')])
    test=compile_java('command-completion-tests',(source/'tests').rglob('*.java'),[classes])
    subprocess.run([tool('java'),'-cp',os.pathsep.join(map(str,[test,classes])),'completion.CompletionTest'],check=True)

def tests():
    classes,deps=server();completion()
    test_classes=compile_java('tests',(ROOT/'server/src/test/java').rglob('*.java'),[classes]+deps)
    cp=os.pathsep.join(map(str,[test_classes,classes]+deps));results=[]
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.voice.VoiceTests'],check=True)
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.world.ResidentChunkSubscriptionsTests'],check=True)
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.world.MeleeApproachTests'],check=True)
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.world.SeasonDecorTests'],check=True)
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.net.IdleClipsTests'],check=True)
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.net.ArtefactEffectTests'],check=True)
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.world.ActorNavigationTests'],check=True)
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.net.VehicleLifecycleTests'],check=True)
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.net.MapExportLeaseTests'],check=True)
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.net.ChatPacketsTests'],check=True)
    fpv=ROOT/'mods/fpv-drones'
    mouse_test=compile_java('fpv-mouse-test',[fpv/'src/fpv/MouseStick.java',fpv/'tests/MouseStickTest.java'])
    subprocess.run([tool('java'),'-Xmx128m','-cp',str(mouse_test),'fpv.MouseStickTest'],check=True)
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.net.ReliableRetryTimingTests'],check=True)
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.client.HandPacketTests'],check=True)
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.EquipmentPlacementTests'],check=True)
    with tempfile.TemporaryDirectory(prefix='inventory-sort-',dir=B/'scratch' if (B/'scratch').exists() else B) as directory:
        subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.inventory.InventorySortTests',directory],check=True)
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.inventory.InventoryDeleteTests'],check=True)
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.net.AdminMenuTests'],check=True)
    results.append('native context-menu delete packet 523 removes exact bag, equipment and storage roots')
    results.append('inventory sort merges identical stacks, packs by family, covers bag/storage and packet 1506 layout')
    for name in ['szserver.inventory.NativeStackRulesTests','szserver.inventory.NativeItemMetadataTests','szserver.net.NativeCreativeSlotTests','szserver.net.InventoryTransferQueueTests','szserver.net.MedicineUseTests','szserver.inventory.QuickSlotsSavedTests']:
        with tempfile.TemporaryDirectory(prefix='inventory-contract-',dir=B) as directory:
            subprocess.run([tool('java'),'-Xmx128m','-cp',cp,name,directory],check=True)
    results.append('native stack constructor defaults, game-object stacksize inheritance and bounded durable bulk-transfer FIFO')
    results.append('medicine exact-root admission, native quick selection inputs, nullable categories, cooldown, expiry and saved persistence flags')
    with tempfile.TemporaryDirectory(prefix='portable-world-',dir=B) as directory:
        subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.world.PortableWorldTests',str(Path(directory).resolve())],check=True)
    results.append('portable worlds, independent regions, corruption rollback and mixed journal migration')
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.world.RegionRecordBoundsTests'],check=True)
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.world.MergedMapCompatibilityTests'],check=True)
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.client.RuntimeFilesTests'],check=True)
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.util.XeonArchiveTests'],check=True)
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.LootboxTests'],check=True)
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.WorldItemTests'],check=True)
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.world.WorldItemPhysicsTests'],check=True)
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.client.NativeMethodsTests'],check=True)
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.client.NativeHttpShutdownTests'],check=True)
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.client.NativePlatformTests'],check=True)
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.client.AllianceRequestTests'],check=True)
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.net.BoltAnomalyTests'],check=True)
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.net.CombatFeedbackTests'],check=True)
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.net.WorldBorderTests'],check=True)
    results.append('thrown bolt anomaly activation and short projectile lifetime')
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.net.SuicideCommandTests'],check=True)
    results.append('give-up packet 1746 alias and /suicide,/kill arity')
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.net.CharacterEffectsTests'],check=True)
    results.append('ungrouped consumable refresh and grouped effect replacement')
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.world.CollisionCaseTests'],check=True)
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.AnomalyRadiusTests'],check=True)
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.AnomalyTests'],check=True)
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.world.AnomalyIndexTests'],check=True)
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.world.HazardZoneTests'],check=True)
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.net.MissingPlacesTests'],check=True)
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.net.FallRescueTests'],check=True)
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp+os.pathsep+str(ROOT/'server/src/main/resources'),'szserver.net.LaterBuildTests'],check=True)
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp+os.pathsep+str(ROOT/'server/src/main/resources'),'szserver.net.VoiceRoomTests'],check=True)
    with tempfile.TemporaryDirectory(prefix='hazard-',dir=B) as directory:
        subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.net.HazardDoseTests',directory],check=True)
        subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.net.WorldEventTests',directory],check=True)
        subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.net.BodyLootTests',directory],check=True)
        subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.net.FighterTests',directory],check=True)
        subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.net.BaseSoundTests',directory],check=True)
        subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.net.FactionChoiceTests',directory],check=True)
        subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.net.ServiceTests',directory],check=True)
        subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.net.ContractBoardTests',directory],check=True)
        subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.net.ReputationTests',directory],check=True)
        subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.net.SocialTests',directory],check=True)
        subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.net.GameRuleTests',directory],check=True)
        subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.net.ArmourPlatesTests'],check=True)
        subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.net.EnergyStoresTests'],check=True)
        subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.net.KnockdownTests',directory],check=True)
        subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.net.PostureTests',directory],check=True)
        subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.net.DialogueTests',directory],check=True)
        subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.net.PostTests',directory],check=True)
        subprocess.run([tool('java'),'-Xmx192m','-cp',cp,'szserver.net.MarketTests',directory],check=True)
        subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.net.NpcQuestTests',directory],check=True)
    results.append('native return descriptor, bridge, parameters and static exclusion: 5 PASS')
    results.append('region slot/overflow/truncation/CRC/healthy-neighbour bounds')
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.inventory.StatValuesTests'],check=True)
    results.append('native unlimited protection remains finite; unrelated invalid stats rejected')
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.inventory.WeaponResourceTests'],check=True)
    subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.net.ReloadAmmoTests'],check=True)
    results.append('authored admin Gauss accepted; nonfinite weapon parameters rejected')
    # These are wholly owned synthetic files, not game data or user saves.
    scratch=B/'scratch';scratch.mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(prefix='map-vitals-',dir=scratch) as directory:
        subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.VitalsMapRecoveryTests',directory],check=True)
    results.append('global inventory receipts defer missing map positions, restore after placement and remain idempotent across checkpoint/restart')
    with tempfile.TemporaryDirectory(prefix='native-grid-',dir=scratch) as directory:
        subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.inventory.NativeGridMigrationTests',directory],check=True)
    with tempfile.TemporaryDirectory(prefix='character-scale-',dir=scratch) as directory:
        subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.net.CharacterScaleTests',directory],check=True)
    results.append('character scale native dimensions, bounded commands, optional-save recovery, native ready bounds and ceiling admission')
    results.append('native grid migration preserves complete items; full bag overflow and interrupted-marker retry')
    with tempfile.TemporaryDirectory(prefix='journal-',dir=scratch) as directory:
        root=Path(directory);(root/'var').mkdir();(root/'results').mkdir()
        subprocess.run([tool('java'),'-Xmx64m','-cp',cp,'szserver.JournalStreamingTests',str(root)],check=True)
        report=json.loads((root/'results/test-journal-streaming.json').read_text('utf8'))
        results.append({'journalAssertions':report['assertions'],'records':report['records']})
    with tempfile.TemporaryDirectory(prefix='gateway-',dir=scratch) as directory:
        subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.net.GatewayRetryTests',directory],check=True)
    results.append('gateway same/fresh-token retry, invalid identity/session, single-use world claim')
    with tempfile.TemporaryDirectory(prefix='authentication-stability-',dir=scratch) as directory:
        subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.net.AuthenticationStabilityTests',directory],check=True)
    results.append('72 full HTTP/gateway/world cycles, Unicode identities, concurrent protocols and cold one-shot recovery')
    with tempfile.TemporaryDirectory(prefix='stat-tuning-',dir=scratch) as directory:
        subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.net.StatTuningTests',directory],check=True)
    results.append('world-scoped stat tuning, UUID isolation, native baselines and reload')
    with tempfile.TemporaryDirectory(prefix='alliances-',dir=scratch) as directory:
        subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.net.AllianceStateTests',directory],check=True)
    for case in ['PortalInteractionTests','PortalLookupTests','SceneInteractionTests','CloneDonorTests','CorpseHeadingPortableTests','ProneAnimationTests','commands.SceneWritePressureTests','net.EjectionCycleTests','net.SnowstormTests','net.NewYearTreeTests','net.FootstepsTests','net.GreenZoneTests','net.DeliveriesTests','net.GiftTests','net.StormEventTests','net.ClientParityTests','net.DigTests','net.SignalTests']:
        subprocess.run([tool('java'),'-Xmx128m','-cp',cp,'szserver.'+case],check=True)
    subprocess.run([tool('java'),'-ea','-Xmx128m','-cp',cp,'szserver.client.SceneLightMigrationTests'],check=True)
    subprocess.run([tool('java'),'-ea','-Xmx128m','-cp',cp,'szserver.client.SceneCombatTests'],check=True)
    results.append('aimed portal UUID/lifecycle, native object states and locks, state-specific door collision, clone donor ID lifetime, editor read/write ordering')
    (B/'verification.json').write_text(json.dumps({'result':'PASS','checks':results,'gameFilesUsed':False,'networkSessionTested':False},indent=2),'utf8')


if __name__=='__main__':
    parser=argparse.ArgumentParser(description=__doc__);parser.add_argument('target',choices=['server','sdk','command-completion','test']);parser.add_argument('--private-resources',action='store_true',help='Package pinned local game resources; never upload this JAR');args=parser.parse_args()
    if args.private_resources and args.target!='server':parser.error('--private-resources requires target server')
    B.mkdir(exist_ok=True)
    if args.target=='server':server(args.private_resources)
    else:{'sdk':sdk,'command-completion':completion,'test':tests}[args.target]()
