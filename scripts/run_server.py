"""Run the source-built server against private inputs, with a separate persistent development world."""
from pathlib import Path
import argparse,hashlib,json,os,shutil,socket,subprocess,threading,zipfile
from game_layout import resolve_game
from build import ROOT,tool,dependencies

def atomic_copy(source,target):
    target.parent.mkdir(parents=True,exist_ok=True)
    temporary=target.with_name(target.name+'.incoming')
    shutil.copyfile(source,temporary)
    temporary.replace(target)

def prop(path):
    value=str(path).replace('\\','/').replace(':','\\:')
    encoded=value.encode('utf-16-be')
    units=[int.from_bytes(encoded[i:i+2],'big') for i in range(0,len(encoded),2)]
    return ''.join(chr(unit) if unit<128 else '\\u%04x'%unit for unit in units)

def server_names(config):
    """Match the server JVM allow-list used by the launcher."""
    from urllib.parse import urlsplit
    names = ['127.0.0.1 localhost', '127.0.0.1 '+socket.gethostname()]
    properties = dict((k.strip(), v.strip()) for k, v in
                      (line.split('=', 1) for line in config.splitlines() if '=' in line))
    try:
        url = urlsplit(properties.get('voice.brokerUrl', '').replace('\\:',':'))
    except ValueError:
        return '\n'.join(names)+'\n'
    if (url.scheme == 'https' and url.hostname and not url.username and
            not properties.get('voice.signerKeyFile')):
        try:
            addresses = socket.getaddrinfo(url.hostname, url.port or 443, type=socket.SOCK_STREAM)
            names.extend(dict.fromkeys(f'{row[4][0]} {url.hostname}' for row in addresses))
        except (OSError, ValueError):
            print('Voice broker DNS unavailable, continuing offline.', flush=True)
    return '\n'.join(names)+'\n'

def refresh_names(process, names, config):
    """Keep the last known address on transient DNS outages."""
    while True:
        try:
            process.wait(timeout=60)
            return
        except subprocess.TimeoutExpired:
            pass
        try:
            updated=server_names(config)
            if process.poll() is not None:return
            if len(updated.splitlines())>2 and updated!=names.read_text('utf-8'):
                tmp=names.with_suffix('.next')
                tmp.write_text(updated,'utf-8')
                tmp.replace(names)
        except OSError as error:
            print('Voice DNS update failed:',error,flush=True)

def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--bundle',type=Path,required=True,help='Compatible private Server folder')
    p.add_argument('--game',type=Path,help='Installed game directory supplying current configs.xeon and boxes.xeon')
    p.add_argument('--map',type=Path,required=True,help='Read-only original Map folder')
    p.add_argument('--state',type=Path,default=ROOT/'.local/server-state',help='Separate persistent state directory')
    p.add_argument('--host',default='127.0.0.1',help='Bind and advertised IP; default loopback')
    p.add_argument('--port',type=int,default=29544,help='Game HTTP port; gateway +1, world +2, admin +100, dev +104')
    a=p.parse_args();bundle=a.bundle.resolve();world=a.map.resolve()
    if not 1024<=a.port<=65431:p.error('Port must be 1024..65431')
    import ipaddress
    try:ipaddress.ip_address(a.host)
    except ValueError:p.error('--host must be an IP address')
    runtime=bundle.parent/'Bootstrap/runtime' if (bundle.parent/'Bootstrap/runtime/game.jar').is_file() else bundle/'runtime'
    for parent,names in [(bundle,['fixtures','source-resources','results/runtime-manifest.json','registries/live-object-codecs.json']),(world,['region','registry.json'])]:
        for name in names:
            if not (parent/name).exists():p.error('Missing private input: '+str(parent/name))
    jar=ROOT/'build/server.jar'
    if not jar.is_file():p.error('Build the server with --private-resources first')
    state=a.state.resolve();state.mkdir(parents=True,exist_ok=True)
    # Hold an OS lock through preparation and the entire Java lifetime.
    with (state/'session.lock').open('a+b') as lock:
        lock.seek(0,2)
        if lock.tell()==0:lock.write(b'0');lock.flush()
        lock.seek(0)
        try:
            if os.name=='nt':
                import msvcrt
                msvcrt.locking(lock.fileno(),msvcrt.LK_NBLCK,1)
            else:
                import fcntl
                fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
        except OSError:p.error('Another source server is using .local/server-state')
        # Java loads classes lazily (including during shutdown). A concurrent build
        # can truncate build/server.jar. Pin a checked copy under the session lock.
        pinned=state/'runtime'/'server.jar'
        if jar.resolve()==pinned.resolve():p.error('State runtime must be separate from build/server.jar')
        atomic_copy(jar,pinned)
        jar=pinned
        with zipfile.ZipFile(jar) as archive:
            damaged=archive.testzip()
            if damaged:p.error('Damaged server archive: '+damaged)
            for name,digest in json.loads((ROOT/'config/private-resources.lock.json').read_text('utf8')).items():
                if name not in archive.namelist() or hashlib.sha256(archive.read(name)).hexdigest()!=digest:p.error('Rebuild: python scripts/build.py server --private-resources')
        for name in ['fixtures','source-resources','results']:
            for source in (bundle/name).iterdir():
                if source.is_file():atomic_copy(source,state/name/source.name)
        config=(ROOT/'config/server.template.properties').read_text('utf8')
        replacements={'ROOT':prop(bundle),'MAP':prop(world),'HOST':a.host,'HTTP':str(a.port),'GAME':str(a.port+1),'WORLD':str(a.port+2),'ADMIN':str(a.port+100),'DEV':str(a.port+104)}
        for key,value in replacements.items():config=config.replace('@'+key+'@',value)
        config='\n'.join('client.runtime='+prop(runtime) if line.startswith('client.runtime=') else line for line in config.splitlines())+'\n'
        if (bundle/'resources/configs.xeon').is_file():
            config+='assets.configs='+prop(bundle/'resources/configs.xeon')+'\nassets.boxes='+prop(bundle/'resources/boxes.xeon')+'\nassets.overrides='+prop(bundle/'resources/overrides')+'\n'
        if a.game:
            game=resolve_game(a.game)
            for key,archive in [('assets.itemConfigs','configs.xeon'),('assets.itemBoxes','boxes.xeon')]:
                for assets in (game['patchassets'],game['modassets']):
                    if assets and (source:=assets/'assets/bundle'/archive).is_file():
                        config+=key+'='+prop(source)+'\n'
                        break
        config=config.replace('game.bindAddress=0.0.0.0','game.bindAddress='+a.host)
        # Settings of this world, read last (same file name as in the launcher).
        overrides=state/'server-overrides.properties'
        if overrides.is_file():config+=overrides.read_text('ascii')+'\n'
        path=state/'server.properties';path.write_text(config,encoding='ascii')
        cp=os.pathsep.join(map(str,[jar]+dependencies()))
        print('Source-built server; persistent state: '+str(state/'data'),flush=True)
        print('Admin health: http://127.0.0.1:'+str(a.port+100)+'/health',flush=True)
        names=state/'known-names.txt';names.write_text(server_names(config),'utf-8')
        command=[tool('java'),'-Djdk.net.hosts.file='+str(names),'-Djava.awt.headless=true','-Dfile.encoding=UTF-8','-Xmx2g','-cp',cp,'szserver.ServerMain',str(path)]
        process=subprocess.Popen(command,cwd=state)
        if 'voice.brokerUrl' in config:
            threading.Thread(target=refresh_names,args=(process,names,config),daemon=True).start()
        try:code=process.wait()
        except KeyboardInterrupt:
            # Java receives the console interrupt and runs its save/shutdown hook.
            print('Waiting for Java to save and stop; keeping the state lock.',flush=True)
            while True:
                try:code=process.wait();break
                except KeyboardInterrupt:print('Still waiting for server shutdown.',flush=True)
        raise SystemExit(code)

if __name__=='__main__':main()
