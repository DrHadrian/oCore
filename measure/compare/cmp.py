import re,sys,pathlib,collections,hashlib
R=['ostats','oshops','ograves','opacbridge','omodcontrol','oradial','onetworkbridge']
def strip(s):
    out=[];i=0;n=len(s)
    while i<n:
        if s.startswith('"""',i):
            j=s.index('"""',i+3)+3; out.append(s[i:j]); i=j
        elif s[i]=='"' or s[i]=="'":
            q=s[i]; j=i+1
            while s[j]!=q: j+=2 if s[j]=='\\' else 1
            out.append(s[i:j+1]); i=j+1
        elif s.startswith('//',i):
            j=s.find('\n',i); i=n if j<0 else j
        elif s.startswith('/*',i): i=s.index('*/',i)+2
        else: out.append(s[i]); i+=1
    return ''.join(out)
NAMES=r'(?i)OPACServerBridge|opacbridge|oNetworkBridge|oModControl|oStats|oShops|oGraves|oRadial'
def norm(p):
    s=strip(p.read_text()); s=re.sub(NAMES,'PLUG',s)
    return [re.sub(r'\s+',' ',l).strip() for l in s.splitlines() if l.strip()]
def load(part):
    d=collections.defaultdict(dict)
    for r in R:
        for p in pathlib.Path(r,'src',part,'java').rglob('*.java'): d[p.stem][r]=p
    return d
if __name__=='__main__':
    for part in ('main','test'):
        d=load(part); print('#####',part)
        rows=[]
        for c,m in d.items():
            if len(m)<2: continue
            g=collections.defaultdict(list)
            for r,p in m.items():
                L=norm(p); g[hashlib.md5('\n'.join(L).encode()).hexdigest()].append((r,len(p.read_text().splitlines())))
            rows.append((-len(m),len(g),c,g))
        for a,b,c,g in sorted(rows,key=lambda x:x[:3]):
            print(f"{c:28} n={-a} variants={b} "+' | '.join(','.join(f'{r}:{l}' for r,l in v) for v in g.values()))
