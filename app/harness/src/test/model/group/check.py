"""기준 모델(rules.py)의 모의 실행: 한 방의 방장은 바뀌지 않는다. 정상 동작, 끼워 넣은 기록, 닫기를 본다."""
import random,sys,time
from rules import *
class App:
    def __init__(s,me,recs): s.me=me; s.recs=dict(recs); s.left=False
    def st(s): return resolve(list(s.recs.values()))
    def heads(s,st):
        h={}
        for r in s.recs.values():
            if r.chain not in('O','L') and r.h in st.okv and (r.chain not in h or h[r.chain].seq<r.seq): h[r.chain]=r
        return [(c,r.h) for c,r in h.items()]
    def unseen(s,prev,seen):
        """나가기 기록 가운데 적을 것: 앞 기록이나 다른 본 기록을 거쳐 닿는 것은 빼고, 해시순으로 LSEEN개까지. 남은 것은 다음 기록이 적는다."""
        reach=set()
        for h in [prev]+[h for _,h in seen]:
            if h: reach|=set(anc(s.recs,h) or ())
        return sorted([('L'+r.writer,r.h) for r in s.recs.values() if r.kind=='leave' and r.h not in reach],key=lambda x:x[1])[:LSEEN]
    def write(s,kind,a=()):
        st=s.st(); o=('O',st.chain[-1].h)
        if kind=='leave': seen=[o]+s.heads(st); r=R('L',s.me,0,None,seen+s.unseen(None,seen),'leave'); s.left=True
        elif st.owner==s.me: seen=s.heads(st); r=R('O',s.me,len(st.chain),st.chain[-1].h,seen+s.unseen(st.chain[-1].h,seen),kind,a)
        else:
            last=max([r for r in s.recs.values() if r.chain==s.me],key=lambda r:r.seq,default=None)
            seen=[o]+[x for x in s.heads(st) if x[0]!=s.me]; prev=last.h if last else None
            r=R(s.me,s.me,last.seq+1 if last else 1,prev,seen+s.unseen(prev,seen),kind,a)
        s.recs[r.h]=r; return r
def sync(apps):
    u={}
    for a in apps: u.update(a.recs)
    for a in apps: a.recs=dict(u)
    return u
def room(k,cap=20,vices=1):
    g=R('O','m0',0,None,[],'genesis',(3,cap)); a=App('m0',{g.h:g})
    for i in range(1,k): a.write('add',(f'm{i}',))
    for i in range(1,vices+1): a.write('promote',(f'm{i}',))
    return [a]+[App(f'm{i}',a.recs) for i in range(1,k)]
def scenarios():
    A=room(6); s=A[0].st(); assert s.owner=='m0' and s.vices==['m1'] and len(s.members)==6
    # 1. 부방장이 들이고 막고 내보낸다. 방장이나 다른 부방장은 내보내지 못한다
    A[0].write('promote',('m2',)); sync(A); A[1].write('add',('m9',)); A[1].write('mute',('m4',True)); A[1].write('kick',('m5',)); A[1].write('kick',('m0',)); A[1].write('kick',('m2',)); sync(A)
    s=A[3].st(); assert 'm9' in s.members and 'm5' not in s.members and 'm0' in s.members and 'm2' in s.members and s.muted=={'m4'}
    # 2. 방장이 아닌 사람이 방장 줄에 쓴 기록은 통하지 않는다 (닫기, 올리기, 방 없애기 포함)
    for w in ('m1','m3','zz'):
        for kind,a in (('close',('x',)),('promote',('m3',)),('dissolve',()),('kick',('m4',)),('demote',('m1',))):
            f=R('O',w,len(s.chain),s.chain[-1].h,[],kind,a); assert sig(resolve(list(A[3].recs.values())+[f]))==sig(s)
    # 3. 방장이 같은 순번에 둘을 쓰면 깨진 방이고, 갈라지기 전 상태에서 멈춘다
    base=dict(A[0].recs); x=A[0].write('kick',('m4',)); A[0].recs=dict(base); y=A[0].write('mute',('m3',True)); t=resolve(list(base.values())+[x,y])
    assert t.frozen and 'm4' in t.members and sig(resolve(list(base.values())+[y,x]))==sig(t)
    # 4. 닫기: 이어지는 방의 첫 기록 해시가 적히고, 그 뒤의 기록은 통하지 않는다. 닫기 둘은 깨진 방이다
    A[0].recs=dict(base); v=A[0].st(); G=R('O','m1',0,None,[],'genesis',snap(v)[:2]+(tuple(m for m in v.order if m!='m0'),tuple(x for x in v.vices if x!='m1'),snap(v)[4],snap(v)[5],v.chain[0].h))
    c=A[0].write('close',(G.h,)); s2=A[0].st(); assert s2.closed==G.h and not s2.frozen
    late=R('O','m0',c.seq+1,c.h,[],'kick',('m3',)); assert sig(resolve(list(A[0].recs.values())+[late]))==sig(s2)
    n=resolve([G]); assert n.owner=='m1' and 'm0' not in n.members and set(n.members)==set(v.members)-{'m0'} and n.muted==v.muted
    c2=R('O','m0',c.seq,c.prev,[],'close',('other',)); assert resolve(list(A[0].recs.values())+[c2]).frozen
    # 5. 내려간 부방장이 예전 줄에 끼워도 통하지 않고, 나간 사람은 명단에서 빠진다
    A=room(6); sync(A); A[1].write('mute',('m4',True)); sync(A); A[0].write('demote',('m1',)); sync(A); s=A[0].st()
    f=R('m1','m1',2,[r for r in A[0].recs.values() if r.chain=='m1'][0].h,[('O',s.chain[-1].h)],'kick',('m3',)); assert 'm3' in resolve(list(A[0].recs.values())+[f]).members
    A[5].write('leave'); sync(A); assert 'm5' not in A[0].st().members
    # 6. 정원: 부방장 둘이 동시에 들여도 정원을 넘지 않는다
    A=room(5,cap=6,vices=2); sync(A); A[1].write('add',('a1',)); A[1].write('add',('a2',)); A[2].write('add',('b1',)); A[2].write('add',('b2',)); sync(A); assert len(A[0].st().members)==6
    print('정해진 상황 6가지 통과')
def fuzz(seed,steps=50,cap=9):
    rnd=random.Random(seed); g=R('O','m0',0,None,[],'genesis',(3,cap)); apps={'m0':App('m0',{g.h:g})}; n=1
    for _ in range(steps):
        me=rnd.choice(list(apps)); A=apps[me]; st=A.st()
        if not A.left and not st.dead and not st.closed and me in st.members:
            assert not st.frozen,('정상 앱만으로 깨졌다',seed)
            others=[m for m in st.members if m!=me]; parts=[m for m in others if m!=st.owner and m not in st.vices]
            role='o' if st.owner==me else 'v' if me in st.vices else 'p'; x=rnd.random()
            if role=='p':
                if x<.04: A.write('leave')
            elif x<.4: m=f'm{n}'; n+=1; A.write('add',(m,)); apps[m]=App(m,A.recs)
            elif x<.55 and parts: A.write('mute',(rnd.choice(parts),rnd.random()<.6))
            elif x<.62: A.write('all',(rnd.random()<.5,))
            elif x<.72 and parts: A.write('kick',(rnd.choice(parts),))
            elif role=='v':
                if x<.76: A.write('leave')
            elif x<.82 and parts and len(st.vices)<st.limit: A.write('promote',(rnd.choice(parts),))
            elif x<.87 and st.vices: A.write('demote',(rnd.choice(st.vices),))
            elif x<.91 and st.vices: A.write('kick',(rnd.choice(st.vices),))
            elif x<.95: A.write('pin')
            elif x<.97: A.write('limit',(rnd.randint(len(st.vices),3),))
        for _ in range(rnd.randint(0,3)): a,b=rnd.choice(list(apps)),rnd.choice(list(apps)); apps[b].recs.update(apps[a].recs)
    return apps,rnd
def forge(rnd,recs,st,names,k):
    """아무나 아무 자리에 끼우는 기록 하나"""
    w=rnd.choice(names+['zz']); tgt=rnd.choice(names); x=rnd.random()
    if x<.45:                                   # 방장 줄의 아무 자리
        p=rnd.randint(1,len(st.chain)); kind=rnd.choice(['add','mute','all','kick','promote','demote','limit','close','dissolve','pin'])
        a={'add':(f'f{k}',),'mute':(tgt,True),'all':(True,),'kick':(tgt,),'promote':(tgt,),'demote':(tgt,),'limit':(rnd.randint(0,5),),'close':('x',),'dissolve':(),'pin':()}[kind]
        seen=[] if rnd.random()<.5 else [(c,r.h) for c,r in {r.chain:r for r in recs if r.chain not in('O','L','A')}.items()]
        return R('O',w,p,st.chain[p-1].h,seen,kind,a)
    mine=sorted([r for r in recs if r.chain==w],key=lambda r:r.seq)      # 자기 줄: 끝에 잇거나 지난 자리에서 갈라 쓴다
    i=rnd.randint(0,len(mine)); prev=mine[i-1].h if i else None
    kind=rnd.choice(['add','kick','mute','all']); a={'add':(f'f{k}',),'mute':(tgt,rnd.random()<.5),'all':(True,),'kick':(tgt,)}[kind]
    return R(w,w,i+1,prev,[('O',rnd.choice(st.chain).h)],kind,a)
def main(secs):
    scenarios(); t=time.time(); c=dict(rooms=0,forged=0,owner_froze=0,owner_changed=0,vice_changed=0,ignored=0); seed=0
    while time.time()-t<secs:
        apps,rnd=fuzz(seed); seed+=1; A=list(apps.values()); u=sync(A); c['rooms']+=1
        st=A[0].st(); assert len({sig(a.st()) for a in A})==1 and not st.frozen
        assert len(st.members)<=st.cap+1+len(st.vices) and st.owner=='m0' and (st.dead or 'm0' in st.members)
        recs=list(u.values()); names=list(apps); evervice={r.a[0] for r in st.chain if r.kind=='promote'}
        for k in range(25):
            f=forge(rnd,recs,st,names,k); c['forged']+=1; s2=resolve(recs+[f])
            if f.writer=='m0':                  # 방장만 자기 방을 깨거나 바꿀 수 있다
                c['owner_froze']+=s2.frozen; c['owner_changed']+=(sig(s2)!=sig(st) and not s2.frozen); continue
            assert not s2.frozen and s2.owner=='m0' and s2.vices==st.vices and s2.dead==st.dead and s2.closed==st.closed and s2.limit==st.limit,('방장이 아닌 사람이 방을 깨거나 역할을 바꿨다',seed-1,f.writer,f.kind)
            if sig(s2)!=sig(st):
                assert f.writer in st.vices and f.chain==f.writer,('지금 부방장이 아닌 사람의 기록이 통했다',seed-1,f.writer,f.kind)
                assert 'm0' in s2.members or st.dead; assert all(v in s2.members for v in s2.vices); assert len(s2.members)<=s2.cap+1+len(s2.vices)
                c['vice_changed']+=1
            else: c['ignored']+=1
    print(c)
if __name__=='__main__': main(float(sys.argv[1]))
