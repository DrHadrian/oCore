import re,sys,collections
sys.path.insert(0, str(__import__('pathlib').Path(__file__).resolve().parent))
from cmp import load,norm,R,strip
import pathlib
def methods(p):
    s='\n'.join(norm(p)); out=[]
    for m in re.finditer(r'(?m)^(?:@Override )?(?:(?:public|private|protected|static|final|abstract|default|synchronized) )*(?:<[^>]+> )?[\w.<>\[\],?@ ]+ (\w+)\([^;{}]*\)(?: throws [\w., ]+)? \{$',s):
        d=0
        for i in range(m.end()-1,len(s)):
            if s[i]=='{': d+=1
            elif s[i]=='}':
                d-=1
                if d==0: break
        body=re.sub(r'\bfinal ','',s[m.start():i+1]); body=re.sub(r'\bjava\.(util|nio|time|io)(\.\w+)*\.(?=[A-Z])','',body)
        out.append((m.group(1),body))
    return out
d=load('main'); skip=set()
for c,m in d.items():
    if len(m)>1 and len({'\n'.join(norm(p)) for p in m.values()})==1: skip.add(c)
idx=collections.defaultdict(list)
for c,m in d.items():
    if c in skip: continue
    for r,p in m.items():
        for n,b in methods(p):
            if b.count('\n')>=4: idx[b].append((r,c,n))
rows=[(len({x[0] for x in v}),b.count('\n')+1,v) for b,v in idx.items() if len({x[0] for x in v})>1]
rows.sort(key=lambda x:(x[2][0][1],-x[0],-x[1]))
tot=0
for n,l,v in rows:
    tot+=(n-1)*l
    print(n,l,v[0][1]+'.'+v[0][2],','.join(sorted({x[0]+(':'+x[1] if x[1]!=v[0][1] else '') for x in v})))
print('duplicate lines that could go (normalised):',tot)
