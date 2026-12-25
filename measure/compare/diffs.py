import sys,difflib
sys.path.insert(0, str(__import__('pathlib').Path(__file__).resolve().parent))
from cmp import load,norm
d=load(sys.argv[1])
for c in sys.argv[2:]:
    m=d[c]; rs=list(m); base=rs[0]
    seen={}
    for r in rs[1:]:
        A,B=[sorted(norm(m[x])[i] for i in range(len(norm(m[x]))) if norm(m[x])[i].startswith('import')) + [l for l in norm(m[x]) if not l.startswith('import')] for x in (base,r)]
        t='\n'.join(difflib.unified_diff(A,B,lineterm='',n=0))
        t='\n'.join(l for l in t.splitlines() if not l.startswith(('---','+++','@@')))
        seen.setdefault(t,[]).append(r)
    for t,r in seen.items(): print(f'##### {c}: {base} -> {r}'); print(t or '(identical apart from import order/comments/names)')
