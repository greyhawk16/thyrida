"""기준 모델(rules.py)에서 시험 벡터를 뽑는다: 기록 묶음과 그 묶음에서 나와야 하는 상태.
쓰는 법: python3 vectors.py > ../../resources/group/vectors.txt   (같은 입력이면 늘 같은 파일이 나온다)

형식 (한 줄에 하나, 빈칸으로 나눈다. 빈 목록과 없는 값은 -)
  room <이름>
  limits <방장 줄 한도> <부방장 줄 한도>     이 방의 case에 쓸 줄 길이 한도. 없으면 4000과 1000
  r <해시> <줄> <쓴 사람> <순번> <앞 기록> <본 기록: 줄=해시,...> <종류> <값...>     이 방의 기록. 0번부터 센다
  case <이름> <기록 번호: 3,5-9,...> <따로 받은 나가기 기록 번호(carry)>
  = owner limit cap order by vices muted all dead frozen closed chain okv            바로 앞 case에서 나와야 하는 상태
종류마다 값: genesis <부방장 수> <정원> [<명단> <부방장> <막힌 사람> <전체 막기> <예전 방>], add/kick/promote/demote <사람>,
  mute <사람> <T|F>, all <T|F>, limit <수>, close <다음 방>, dissolve/pin/leave 없음
상태: order는 명단(들어온 순서), by는 명단의 사람마다 들인 기록의 번호, chain은 인정된 방장 줄, okv는 인정된 부방장 기록(번호순)
"""
import random,sys
import check,rules
from rules import *

def tok(x):
    if x is True: return 'T'
    if x is False: return 'F'
    if isinstance(x,(tuple,list,set,frozenset)): return ','.join(x) or '-'
    return str(x)

class Room:
    def __init__(s,name,limits=None): s.name=name; s.recs=[]; s.idx={}; s.cases=[]; s.seen=set(); s.limits=limits
    def add(s,r):
        if r.h not in s.idx: s.idx[r.h]=len(s.recs); s.recs.append(r)
        return s.idx[r.h]
    def case(s,label,recs,carry=()):
        ids=frozenset(s.add(r) for r in recs); c=frozenset(s.add(r) for r in carry)
        if (ids,c) in s.seen: return
        s.seen.add((ids,c)); s.cases.append((label,sorted(ids),sorted(c),resolve([s.recs[i] for i in ids],carry=[s.recs[i] for i in c])))
    def ranges(s,ids):
        out=[]; i=0
        while i<len(ids):
            j=i
            while j+1<len(ids) and ids[j+1]==ids[j]+1: j+=1
            out.append(str(ids[i]) if i==j else f'{ids[i]}-{ids[j]}'); i=j+1
        return ','.join(out) or '-'
    def dump(s,out):
        out.append(f'room {s.name}')
        if s.limits: out.append(f'limits {s.limits[0]} {s.limits[1]}')
        for r in s.recs:
            seen=','.join(f'{c}={h}' for c,h in r.seen) or '-'
            out.append(' '.join(['r',r.h,r.chain,r.writer,str(r.seq),r.prev or '-',seen,r.kind]+[tok(x) for x in r.a]))
        for label,ids,carry,st in s.cases:
            out.append(f'case {label} {s.ranges(ids)} {s.ranges(carry)}')
            n=lambda hs: ','.join(str(s.idx[h]) for h in hs) or '-'
            out.append(' '.join(['=',st.owner,str(st.limit),str(st.cap),tok(st.order),n(st.members[m].h for m in st.order),tok(st.vices),tok(sorted(st.muted)),
                tok(st.all),tok(st.dead),tok(st.frozen),st.closed or '-',n(r.h for r in st.chain),n(sorted(st.okv,key=lambda h:s.idx[h]))]))

def scenarios():
    """check.py의 정해진 상황에서 모델이 계산한 묶음을 모두 받아 적는다."""
    room=Room('scenarios'); real=check.resolve
    def spy(recs,carry=()):
        recs=list(recs)
        if any(r.kind=='genesis' for r in recs): room.case(f's{len(room.cases)}',recs,carry)
        return real(recs,carry)
    check.resolve=spy
    try: check.scenarios()
    finally: check.resolve=real
    return room

def fuzzed(seed):
    apps,rnd=check.fuzz(seed,cap=rnd_cap(seed)); room=Room(f'fuzz{seed}'); g=next(r for a in apps.values() for r in a.recs.values() if r.kind=='genesis')
    views=[(m,list(a.recs.values())) for m,a in apps.items()]
    u=check.sync(list(apps.values())); recs=list(u.values()); st=resolve(recs)
    room.case('all',recs)
    for m,v in rnd.sample(views,min(6,len(views))): room.case(f'view-{m}',v)          # 아직 다 받지 못한 앱
    for k in range(6): room.case(f'part{k}',[g]+rnd.sample(recs,rnd.randint(1,len(recs))))   # 앞 기록이 빠진 묶음
    for k in range(25):                                                               # 아무나 아무 자리에 끼운 기록
        f=check.forge(rnd,recs,st,list(apps),k); room.case(f'forged{k}-{f.writer}-{f.kind}',recs+[f])
    for kind,a in (('dissolve',()),('close',('next',))):                              # 방장이 방을 끝낸 뒤의 기록은 통하지 않는다
        f=R('O','m0',len(st.chain),st.chain[-1].h,[],kind,a); late=R('O','m0',f.seq+1,f.h,[],'kick',(rnd.choice(list(apps)),))
        room.case(f'owner-{kind}',recs+[f]); room.case(f'owner-{kind}-late',recs+[f,late])
    for k,l in enumerate([r for r in recs if r.kind=='leave'][:3]):                   # 예전 방에서 넘어온 나가기
        room.case(f'carry{k}',[r for r in recs if r.h!=l.h],[l])
    return room

def crafted():
    """무작위 방에서 잘 나오지 않는 경우를 손으로 만든다: 정원 다툼, 갈라진 부방장 줄, 방장의 나가기, 내보내기와 올리기가 겹친 때."""
    room=Room('crafted'); App=check.App
    def start(k,cap,vices): A=check.room(k,cap=cap,vices=vices); check.sync(A); return A
    # 정원이 한 자리 남았을 때 부방장 둘이 동시에 들인다: 확정하지 않은 것끼리는 순번이 낮고 먼저 부방장이 된 쪽
    A=start(5,6,2); A[1].write('add',('a1',)); A[1].write('add',('a2',)); mine=dict(A[1].recs); A[2].write('add',('b1',)); A[2].write('add',('b2',))
    room.case('cap-race',list(mine.values())+list(A[2].recs.values()))
    A[0].recs.update(A[2].recs); A[0].write('pin')                                   # 방장이 한쪽만 보고 확정하면 그쪽이 먼저다
    room.case('cap-pinned',list(mine.values())+list(A[0].recs.values()))
    A[0].recs.update(mine); A[0].write('pin'); room.case('cap-pinned-both',list(A[0].recs.values()))
    # 정원이 찬 뒤에도 방장이 부방장으로 올린 사람은 밀려나지 않는다
    A=start(5,6,2); A[1].write('add',('a1',)); mine=dict(A[1].recs); A[0].write('add',('x',)); room.case('cap-full',list(mine.values())+list(A[0].recs.values()))
    A[0].write('promote',('a1',)); room.case('cap-full-named',list(mine.values())+list(A[0].recs.values()))
    A[0].recs.update(mine); A[0].write('pin'); room.case('cap-full-named-pinned',list(A[0].recs.values()))
    # 부방장이 자기 줄을 둘로 갈라 쓴다: 방장이 확정한 쪽만, 나갔으면 나가기 기록이 아는 쪽만 인정한다
    A=start(6,20,1); base=dict(A[1].recs); x=A[1].write('kick',('m3',)); A[1].recs=dict(base); y=A[1].write('mute',('m4',True)); z=A[1].write('kick',('m5',))
    both=list(base.values())+[x,y,z]; room.case('fork',both); room.case('fork-one',list(base.values())+[y,z])
    o=App('m0',dict(base)); o.recs[x.h]=x; o.write('pin'); room.case('fork-pinned-x',both+list(o.recs.values()))
    o=App('m0',dict(base)); o.recs[y.h]=y; o.write('pin'); room.case('fork-pinned-y',both+list(o.recs.values()))
    v=App('m1',dict(base)); v.recs[x.h]=x; l=v.write('leave'); room.case('fork-left-x',both+[l])
    v=App('m1',dict(base)); v.recs[y.h]=y; v.recs[z.h]=z; l2=v.write('leave'); room.case('fork-left-yz',both+[l2])
    v=App('m1',dict(base)); v.recs[y.h]=y; l3=v.write('leave'); room.case('fork-left-y',both+[l3]); room.case('fork-left-twice',both+[l,l2])
    room.case('fork-carry',both,[l])
    # 방장이 쓴 나가기는 통하지 않는다. 방장은 방을 닫거나 없애서 나간다
    A=start(4,20,1); l=A[0].write('leave'); room.case('owner-leave',list(A[0].recs.values())); room.case('owner-leave-carry',[r for r in A[0].recs.values() if r.h!=l.h],[l])
    # 부방장이 내보내는 동시에 방장이 그 사람을 부방장으로 올렸다면 방장을 따라 남는다
    A=start(5,20,1); k=A[1].write('kick',('m3',)); p=A[0].write('promote',('m3',)); room.case('kick-and-promote',list(A[0].recs.values())+[k])
    A[1].recs.update(A[0].recs); k2=A[1].write('kick',('m3',)); room.case('kick-after-promote',list(A[1].recs.values()))
    A[0].recs.update(A[1].recs); A[0].write('demote',('m3',)); A[1].recs.update(A[0].recs); k3=A[1].write('kick',('m3',)); room.case('kick-after-demote',list(A[1].recs.values()))
    # 막기: 방장과 부방장이 동시에 바꾸면 방장, 부방장끼리는 먼저 된 사람, 보고 나서 바꾼 것은 나중 것
    A=start(6,20,2); a=A[1].write('mute',('m4',True)); b=A[2].write('mute',('m4',False)); room.case('mute-vices',list(A[0].recs.values())+[a,b])
    c=A[0].write('mute',('m4',False)); room.case('mute-owner',list(A[0].recs.values())+[a]); A[2].recs.update(A[0].recs); A[2].recs[a.h]=a
    d=A[2].write('mute',('m4',True)); room.case('mute-later',list(A[2].recs.values())+[a])
    e=A[1].write('all',(True,)); f=A[2].write('all',(False,)); room.case('all-one',list(A[2].recs.values())); room.case('all-vices',list(A[2].recs.values())+[e])
    # 부방장 수 한도는 3까지다. 넘는 값을 적은 기록은 통하지 않는다
    A=start(3,20,1); base=dict(A[0].recs); A[0].write('limit',(3,)); room.case('limit-3',list(A[0].recs.values()))
    A[0].recs=dict(base); A[0].write('limit',(4,)); room.case('limit-4',list(A[0].recs.values()))
    # 한도 0은 부방장을 두지 않는 방이다. 부방장이 있으면 0으로 줄이지 못하고, 0인 방에서는 올리지 못한다
    A[0].recs=dict(base); A[0].write('limit',(0,)); room.case('limit-0-with-vice',list(A[0].recs.values()))
    A[0].recs=dict(base); A[0].write('demote',('m1',)); A[0].write('limit',(0,)); none=dict(A[0].recs); room.case('limit-0',list(A[0].recs.values()))
    A[0].write('promote',('m2',)); room.case('limit-0-promote',list(A[0].recs.values()))
    A[0].recs=dict(none); A[0].write('limit',(1,)); A[0].write('promote',('m2',)); room.case('limit-0-then-1',list(A[0].recs.values()))
    # 기록 하나가 가리키는 나가기 기록은 32개까지다. 넘으면 그 기록은 없는 것으로 친다
    A=start(3,20,1); base=list(A[0].recs.values()); st=A[0].st(); g=st.chain[0]
    ls=[R('L',f'q{i:02}',0,None,[('O',g.h)],'leave') for i in range(33)]
    for n in (32,33):
        z=R('O','m0',len(st.chain),st.chain[-1].h,[('L'+l.writer,l.h) for l in ls[:n]],'mute',('m2',True)); room.case(f'leaves-seen-{n}',base+ls[:n]+[z])
    return room

def limited():
    """줄 길이 한도. 진짜 한도(4000, 1000)는 벡터로 싣기에 너무 길어서, 이 방만 한도를 6과 4로 줄여 같은 규칙을 본다."""
    keep=(rules.OMAX,rules.VMAX); rules.OMAX,rules.VMAX=6,4
    try:
        room=Room('limited',(6,4)); A=check.room(4,cap=20,vices=1)          # 방장 줄: 0 첫 기록, 1~3 들임, 4 올림
        A[0].write('mute',('m2',True)); room.case('owner-under',list(A[0].recs.values()))
        A[0].write('mute',('m3',True)); room.case('owner-at',list(A[0].recs.values()))       # 순번 6: 마지막으로 유효하다
        base=dict(A[0].recs); x=A[0].write('kick',('m2',)); room.case('owner-over',list(A[0].recs.values()))   # 순번 7: 없는 것으로 친다
        A[0].recs=dict(base); st=A[0].st(); y=R('O','m0',7,st.chain[-1].h,[],'kick',('m3',))
        room.case('owner-over-fork',list(base.values())+[x,y])                                # 한도 밖에서 갈라져도 방은 깨지지 않는다
        v=A[1]; v.recs.update(base); out=[v.write('mute',('m2',False))]
        for i in range(4): out.append(v.write('mute',('m3',i%2==1)))                         # 부방장 줄 순번 1~5
        room.case('vice-under',list(base.values())+out[:3]); room.case('vice-at',list(base.values())+out[:4]); room.case('vice-over',list(base.values())+out)
        return room
    finally: rules.OMAX,rules.VMAX=keep

def rnd_cap(seed): return (9,9,9,5,20)[seed%5]

if __name__=='__main__':
    out=[]
    for l in __doc__.strip().split('\n'): out.append(('# '+l).rstrip())
    old=sys.stdout; sys.stdout=sys.stderr
    rooms=[scenarios()]+[fuzzed(seed) for seed in range(50)]+[crafted(),limited()]
    sys.stdout=old
    for r in rooms: r.dump(out)
    print('\n'.join(out))
    print(f'rooms {len(rooms)} records {sum(len(r.recs) for r in rooms)} cases {sum(len(r.cases) for r in rooms)}',file=sys.stderr)
