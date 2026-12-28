"""그룹 권한 규칙의 기준 모델. 한 방의 방장은 바뀌지 않는다. 상태는 기록 집합만의 함수다. 도착 순서와 시각은 쓰지 않는다.
Kotlin 구현(app/core의 Rules.kt)은 vectors.py가 뽑은 시험 벡터로 이 모델과 맞춘다. 규칙을 바꾸면 여기부터 고친다."""
import hashlib
CAP=40
# 줄의 길이 한도: 방장 줄은 순번 OMAX까지, 부방장 줄은 사람마다 VMAX까지 유효하다. 넘는 기록은 없는 것으로 친다.
# 기록이 끝없이 쌓여 방이 느려지지 않게 한다. 방장은 한도에 닿기 전에 방을 닫고 이어야 한다.
OMAX=4000; VMAX=1000
# 부방장 수 한도의 최댓값. 부방장 줄마다 기록에 "본 기록"이 하나씩 붙으므로, 부방장이 많으면 기록이 커진다.
VLIMIT=3
# 기록 하나가 가리킬 수 있는 나가기 기록의 수. 넘는 기록은 없는 것으로 친다. 쓰는 쪽은 다른 본 기록을 거쳐 닿는 나가기는 적지 않는다.
LSEEN=32
def leaves_seen(r): return sum(1 for c,_ in r.seen if c.startswith('L'))
class R:
    __slots__=('chain','writer','seq','prev','seen','kind','a','h')
    def __init__(s,chain,writer,seq,prev,seen,kind,a=()):
        s.chain,s.writer,s.seq,s.prev,s.seen,s.kind,s.a=chain,writer,seq,prev,tuple(sorted(seen)),kind,a
        s.h=hashlib.sha256(repr((chain,writer,seq,prev,s.seen,kind,a)).encode()).hexdigest()[:16]
class State: pass
_memo={}
def resolve(recs,carry=()):
    """carry: 새로 시작하기 전 방에서 쓰였지만 새 첫 기록에 반영되지 못한 나가기 기록. 본인 서명이라 누가 내놓아도 유효하다."""
    key=(frozenset(r.h for r in recs),frozenset(r.h for r in carry),OMAX,VMAX)
    if key not in _memo:
        if len(_memo)>100000: _memo.clear()
        _memo[key]=_resolve({r.h:r for r in recs},carry)
    return _memo[key]
def anc(by,h):
    out={};todo=[h]
    while todo:
        x=todo.pop()
        if x in out or x is None: continue
        if x not in by: return None          # 빠진 기록이 있으면 아직 적용하지 않는다
        r=by[x]; out[x]=r; todo.append(r.prev); todo+=[q for _,q in r.seen]
    return out
OWNERKINDS=('add','mute','all','kick','promote','demote','limit','close','dissolve','pin')
def _resolve(by,carry=()):
    by={h:r for h,r in by.items() if leaves_seen(r)<=LSEEN}; carry=[x for x in carry if leaves_seen(x)<=LSEEN]
    complete={h:a for h in by if (a:=anc(by,h)) is not None}
    recs=[by[h] for h in complete]
    for x in carry:                               # 예전 방의 나가기: 새 방의 어떤 기록도 모르는 나가기로 다룬다
        if x.kind=='leave' and x.chain=='L' and x.h not in complete: by[x.h]=x; complete[x.h]={x.h:x}; recs.append(x)
    knows=lambda x,y: y.h in complete[x.h] and x.h!=y.h
    leaves={}
    for r in sorted(recs,key=lambda r:r.h):
        if r.kind=='leave' and r.chain=='L': leaves.setdefault(r.writer,r)
    st=State(); st.frozen=False; st.dead=False
    gen=sorted([r for r in recs if r.kind=='genesis'],key=lambda r:r.h)
    g=gen[0]; chain=[g]; owner=g.writer; limit=g.a[0]; vices=[]
    cap=g.a[1] if len(g.a)>1 else CAP          # 정원은 방을 만든 첫 기록에 적는다
    terms={}; roles={owner:[[0,None,g]]}
    # 새로 시작한 방의 첫 기록에는 그때의 명단, 부방장, 막힌 사람이 들어 있다
    roster=g.a[2] if len(g.a)>2 else (g.writer,)
    init_muted=set(g.a[4]) if len(g.a)>4 else set(); init_all=g.a[5] if len(g.a)>5 else False
    for k,v in enumerate(g.a[3] if len(g.a)>3 else ()):
        vices.append(v); terms[v]=[[k-len(g.a[3]),None,None]]; roles.setdefault(v,[]).append([0,None,g])
    def start(v,j,r): roles.setdefault(v,[]).append([j,None,r])
    def stop(v,j):
        if roles.get(v) and roles[v][-1][1] is None: roles[v][-1][1]=j
    def endterm(v,r,j):
        t=terms.get(v)
        if t and t[-1][1] is None: t[-1][1]=j; t[-1][2]=dict(r.seen).get(v)
    st.closed=None
    while True:                                    # 방장 줄: 쓰는 사람은 방을 만든 방장 한 사람뿐이다
        j=len(chain); head=chain[-1]
        if j>OMAX: break                            # 한도를 넘는 순번은 유효하지 않다
        C=[r for r in recs if r.chain=='O' and r.seq==j and r.prev==head.h and r.writer==owner and r.kind in OWNERKINDS and valid(r,vices,limit,owner)]
        if not C: break
        if len(C)>1: st.frozen=True; break         # 같은 순번에 두 기록: 방이 깨진다
        r=C[0]; chain.append(r); k=r.kind
        if k=='promote': vices.append(r.a[0]); terms.setdefault(r.a[0],[]).append([j,None,None]); start(r.a[0],j,r)
        elif k in('demote','kick') and r.a[0] in vices: vices.remove(r.a[0]); endterm(r.a[0],r,j); stop(r.a[0],j)
        elif k=='limit': limit=r.a[0]
        elif k=='close': st.closed=r.a[0]; break   # 닫기: 이어지는 방의 첫 기록 해시를 적는다. 그 뒤로는 아무것도 바뀌지 않는다
        elif k=='dissolve': st.dead=True; break
    st.owner=owner; st.limit=limit; st.chain=chain   # 깨진 방은 갈라지기 전까지만 인정한다
    inchain={r.h:i for i,r in enumerate(chain)}
    def oseq(r): return max([inchain[h] for h in complete[r.h] if h in inchain] or [-1])
    ok=[]
    rank={v:ts[-1][0] for v,ts in terms.items()}
    for v,ts in terms.items():
        mine=[r for r in recs if r.chain==v and r.writer==v]
        pinned=set()
        for r in chain:
            h=dict(r.seen).get(v)
            while h and h in by and h not in pinned: pinned.add(h); h=by[h].prev
        cur=None; seq=1
        while True:
            if seq>VMAX: break
            c=[r for r in mine if r.seq==seq and r.prev==cur]
            if len(c)>1:                                       # 두 줄을 쓴 부방장: 방장이 확정한 데까지만. 나간 사람이면 나가기 기록이 아는 줄까지
                p=[r for r in c if r.h in pinned]
                c=p if p or v not in leaves else [r for r in c if r.h in complete[leaves[v].h]]
            if len(c)!=1: break
            r=c[0]; cur=r.h; seq+=1; os=oseq(r)
            if v in leaves and r.h not in complete[leaves[v].h] and r.h not in pinned: break
            if r.kind not in('add','mute','all','kick'): continue
            for a,b,cut in ts:
                if a<=os and (b is None or os<b):
                    if b is None: ok.append(r)
                    else:
                        x=cut
                        while x:
                            if x==r.h: ok.append(r); break
                            x=by[x].prev
    st.okv={r.h for r in ok}
    def protected(K):
        X=K.a[0]; os=oseq(K)
        for a,b,r in roles.get(X,[]):
            if a<=os and (b is None or os<b): return True
            if a>os and not knows(r,K): return True
        return False
    # 명단: 받은 순서와 기록이 주장하는 시점에 기대지 않는다
    gone=set()
    for r in chain:
        if r.kind=='kick': gone.add(r.a[0])
    for r in ok:
        if r.kind=='kick' and not protected(r): gone.add(r.a[0])
    for r in leaves.values():
        if r.writer!=owner: gone.add(r.writer)
    # 방장 줄에 이름이 나온 사람은 부방장의 들임에 밀리지 않는다
    named={owner}|set(vices)   # 지금 역할이 있는 사람은 부방장의 들임에 밀리지 않는다
    pinpos={}
    for i,r in enumerate(chain):
        for h in complete[r.h]:
            pinpos.setdefault(h,i)                 # 방장 줄이 그 기록을 처음 본 자리
    BIG=10**9
    joins=[((0,0,k,0,''),m,g) for k,m in enumerate(roster)]+[((0,i,0,0,''),r.a[0],r) for i,r in enumerate(chain) if r.kind=='add']
    for r in ok:
        if r.kind!='add': continue
        if r.a[0] in named: joins.append(((0,pinpos.get(r.h,BIG),r.seq,rank[r.writer],r.h),r.a[0],r))
        elif r.h in pinpos: joins.append(((1,pinpos[r.h],r.seq,rank[r.writer],r.h),r.a[0],r))
        else: joins.append(((2,r.seq,rank[r.writer],0,r.h),r.a[0],r))   # 방장이 아직 못 본 들임: 순번이 낮은 것부터
    joins.sort(key=lambda e:e[0])
    members={}; order=[]
    for _,m,r in joins:
        if m in gone or m in members: continue
        if len(members)>=cap and m not in named: continue
        members[m]=r; order.append(m)
    st.members=members; st.order=[m for m in order if m in members]; st.vices=[v for v in vices if v in members]
    def reg(ws):
        mx=[w for w in ws if not any(knows(x,w) for x in ws)]
        if not mx: return None
        return min(mx,key=lambda r:(0,-r.seq,r.h) if r.chain=='O' else (1,rank[r.writer],r.h))
    st.muted=set()
    for m in members:
        if m==owner or m in st.vices: continue
        w=reg([r for r in chain+ok if r.kind in('mute','promote') and r.a[0]==m])
        if (w and w.kind=='mute' and w.a[1]) or (w is None and m in init_muted): st.muted.add(m)
    w=reg([r for r in chain+ok if r.kind=='all']); st.all=bool(w.a[0]) if w else init_all
    st.cap=cap
    return st
def valid(r,vices,limit,o):
    k,a=r.kind,r.a
    if k=='promote': return a[0] not in vices and a[0]!=o and len(vices)<limit
    if k=='demote': return a[0] in vices
    if k=='limit': return len(vices)<=a[0]<=VLIMIT
    if k=='kick': return a[0]!=o
    return k in('add','mute','all','dissolve','pin','close')
def sig(s): return (s.owner,tuple(s.vices),frozenset(s.members),frozenset(s.muted),s.all,s.dead,s.frozen,s.closed)

def snap(st): return (st.limit,st.cap,tuple(st.order),tuple(st.vices),tuple(sorted(st.muted)),st.all)
