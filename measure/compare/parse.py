import re,sys,pathlib,json,statistics as st,collections
D=pathlib.Path(sys.argv[1])/'server'
sys.path.insert(0, str(__import__('pathlib').Path(__file__).resolve().parent))
from cmp import load,norm
NAMES=['oStats','oShops','oGraves','OPACServerBridge','oModControl','oRadial','oNetworkBridge']
PK={'oStats':'oStats','oShops':'oShops','oGraves':'oGraves','oPACServerBridge':'OPACServerBridge','oModControl':'oModControl','oRadial':'oRadial','oNetworkBridge':'oNetworkBridge'}
res=json.loads((D/'results.json').read_text())
def ms(v): return f"{st.median(v):.0f} [{min(v):.0f}-{max(v):.0f}]"
g=collections.defaultdict(lambda:collections.defaultdict(list))
for b in res['boots']:
    l=b['label']; k=re.sub(r'-\d+$','',l)
    g[k]['done_s*1000'].append(b['done_s']*1000); g[k]['stop_ms'].append(b['stop_s']*1000)
    log=(D/(l+'.log')).read_text()
    t={}
    for n in NAMES:
        a=re.search(rf'^(\d+) \w+ \[{n}\] Enabling',log,re.M); e=re.search(rf'^(\d+) \w+ \[{n}\] {n} \S+ enabled',log,re.M)
        if a and e: g[k]['enable '+n].append(int(e[1])-int(a[1]))
    en=[int(x) for x in re.findall(r'^(\d+) \w+ \[(?:%s)\] (?:Enabling|\S+ \S+ enabled|Startup)'%'|'.join(NAMES),log,re.M)]
    if en: g[k]['enable ALL'].append(max(en)-min(en))
    p=D/(l+'.metaspace.txt')
    if p.exists():
        m=p.read_text(); ncls=0;tot=0
        head=re.search(r'Usage per loader|Total Usage',m)
        for blk in re.split(r'\n\s*\d+: CLD ',m)[1:]:
            c=re.findall(r'^\s+\d+:\s+(\S+)',blk,re.M); u=re.search(r'Both:.*?(\d+) bytes \([\s\d<>.]*%\) used',blk)
            cap=re.search(r'Both:\s+\d+ chunks?,\s+(\d+) bytes capacity',blk)
            used=int(u[1]) if u else 0; ncls+=len(c); tot+=used
            own=[x for x in c if x.startswith('de.drhadrian.')]
            if own:
                n=PK[own[0].split('.')[2]]
                g[k]['classes '+n].append(len(own)); g[k]['meta KB '+n].append(used/1024)
                if l.endswith('all-1') or 'mysql' in l: g[k].setdefault('list',{}).setdefault(n,set()).update(own)
        g[k]['classes total'].append(ncls); g[k]['metaspace KB total'].append(tot/1024)
    p=D/(l+'.threads.txt')
    if p.exists():
        T=re.findall(r'^"([^"]+)"',p.read_text(),re.M); g[k]['threads'].append(len(T)); g[k]['tn']=T
    p=D/(l+'.histogram.txt')
    if p.exists(): g[k]['live heap KB'].append(int(re.search(r'^Total\s+\d+\s+(\d+)',p.read_text(),re.M)[1])/1024)
for k in g:
    print('==',k)
    for m,v in g[k].items():
        if m not in('list','tn'): print(f'   {m:28} {ms(v)}  n={len(v)}')
main=load('main')
def shared(c):
    top=c.split('.')[-1].split('$')[0].split('/')[0]
    m=main.get(top); return m and len(m)>=4 and len({'\n'.join(norm(p)) for p in m.values()})==1 
for k in ('paper-all','paper-all-mysql'):
    L=g[k].get('list',{}); s=0;t=0
    for n,cs in L.items():
        x=[c for c in cs if shared(c)]; s+=len(x); t+=len(cs); print(k,n,'loaded',len(cs),'of these identical shared classes',len(x))
    print(k,'sum',t,'shared copies loaded',s,'distinct',len({c.split('.')[-1].split('/')[0] for cs in L.values() for c in cs if shared(c)}))
print([x for x in g['paper-all-mysql'].get('tn',[]) if re.search('Hikari|MySQL|mysql|mariadb|Storage|action log|Log|housekeeper|connection',x,re.I)])
j=pathlib.Path(sys.argv[1])/'jmh.json'
for b in json.loads(j.read_text()):
    p=b['primaryMetric']; al=b['secondaryMetrics'].get('gc.alloc.rate.norm',{}).get('score',0)
    e=p['scoreError']; e=f'{e:10.1f}' if isinstance(e,(int,float)) else e
    print(f"{b['benchmark'].split('.',1)[1]:42}{str(b.get('params',{}).get('otherPlugins','')):3}{p['score']:12.1f} ±{e} {p['scoreUnit']} {al:12.0f} B/op")
