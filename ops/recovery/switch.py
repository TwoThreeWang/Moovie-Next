"""沿用恢复环境的容器策略，逐个切换 Web 与 Worker。"""
import os,sys,subprocess,json,fcntl,runpy,time,re
from pathlib import Path

os.umask(0o077)
boot=runpy.run_path('/usr/local/sbin/recovery-start.py')
run=boot['run']
targets=['recovery-moovie','recovery-moovie-worker']
routes=Path('/usr/local/sbin/netcup-routes.py')
def start(name):
    # 启动失败时保留 Docker 的原始错误，供排查权限和网络问题。
    subprocess.run(['docker','start',name],stdout=subprocess.DEVNULL,check=True,timeout=45)
    if routes.is_file():
        run(str(routes),name)

lock=open('/run/recovery-sites.lock','a')
fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
boot['verify_guard']()
manifest=Path('/etc/recovery-sites/images.json')
old=json.loads(manifest.read_text())
def write_manifest(images):
    tmp=manifest.with_suffix('.new')
    tmp.write_text(json.dumps(images,sort_keys=True))
    tmp.replace(manifest)
for name in boot['NETWORKS']:
    if not boot['check_container'](name,old):raise SystemExit('Stopped service '+name)
def inspect(name):
    return json.loads(run('docker','inspect','--type','container',name))[0]
def options(c):
    h=c['HostConfig']
    cfg=c['Config']
    args=['--restart','no','--read-only','--cap-drop','ALL','--security-opt','no-new-privileges','--user','65534:65534','--label','recovery.scope=a2','--memory',str(h['Memory']),'--cpus',str(h['NanoCpus']/1e9),'--pids-limit',str(h['PidsLimit']),'--tmpfs','/tmp:size=64m,mode=1777','--log-opt','max-size=10m','--log-opt','max-file=2']
    if cfg['User']!='65534:65534' or not h['ReadonlyRootfs'] or h['Privileged'] or h['CapAdd'] or h['Devices']:raise SystemExit('Unexpected privileges')
    for net,v in c['NetworkSettings']['Networks'].items():
        network='name='+net+',ip='+v['IPAddress']
        if 'GwPriority' in v:
            network+=',gw-priority='+str(v['GwPriority'])
        elif not routes.is_file():
            raise SystemExit('Docker 缺少网关优先级，且没有路由恢复脚本')
        args+=['--network',network]
    for m in c['Mounts']:
        src,dst=m['Source'],m['Destination']
        if m['Type']!='bind' or not src.startswith('/run/recovery-live-a2/'):raise SystemExit('Unexpected mount')
        args+=['--mount','type=bind,src='+src+',dst='+dst+('' if m['RW'] else ',readonly')]
    for line in cfg['Env']:
        key=line.split('=',1)[0]
        if key in {'BIND','PUBLIC_URL','PORT','DATA_DIR','DB_MAX_CONNS','GOMEMLIMIT'}:args+=['-e',line]
        elif key not in {'TZ','PATH'}:raise SystemExit('Unexpected environment '+key)
    if cfg['Entrypoint']==['/worker']:args+=['--entrypoint','/worker']
    elif cfg['Entrypoint']!=['/app']:raise SystemExit('Unexpected entrypoint')
    return args
settings={n:options(inspect(n)) for n in targets}
if sys.argv[1:] == ["--check"]:
    print('生产容器和防火墙预检通过')
    sys.exit()
if len(sys.argv) != 2:
    raise SystemExit('需要镜像 ID')
image=sys.argv[1]
if not re.fullmatch('sha256:[0-9a-f]{64}',image):
    raise SystemExit('镜像 ID 无效')
suffix=str(int(time.time()))
backups={n:n+'-prev-'+suffix for n in targets}
staged={n:n+'-new-'+suffix for n in targets}
for n in targets:
    run('docker','create','--name',staged[n],*settings[n],image)
images=dict(old)
changed=[]
try:
    for n in targets:
        run('docker','stop','-t','20',n)
        try:
            run('docker','rename',n,backups[n])
        except BaseException:
            start(n)
            raise
        changed.append(n)
        run('docker','rename',staged[n],n)
        start(n)
        images[n]=image
        for i in range(20):
            try:
                if not boot['check_container'](n,images):raise RuntimeError('stopped')
                boot['ready'](n)
                break
            except (subprocess.SubprocessError,OSError,RuntimeError):
                if i==19:raise
                time.sleep(1)
        print('PASS',n,flush=True)
    write_manifest(images)
except BaseException:
    for n in reversed(changed):
        if subprocess.run(['docker','inspect',n],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL).returncode==0:
            run('docker','stop','-t','5',n)
            run('docker','rename',n,n+'-failed-'+suffix)
        run('docker','rename',backups[n],n)
        start(n)
    write_manifest(old)
    print('Rolled back containers',flush=True)
    raise
print('已切换，旧容器：',*backups.values())
