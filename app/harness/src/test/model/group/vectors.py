"""기준 모델(rules.py)에서 시험 벡터를 뽑는다: 기록 묶음과 그 묶음에서 나와야 하는 상태.
쓰는 법: python3 vectors.py > ../../resources/group/vectors.txt   (같은 입력이면 늘 같은 파일이 나온다)

형식 (한 줄에 하나, 빈칸으로 나눈다. 빈 목록과 없는 값은 -)
  room <이름>
  r <해시> <줄> <쓴 사람> <순번> <앞 기록> <본 기록: 줄=해시,...> <종류> <값...>     이 방의 기록. 0번부터 센다
  case <이름> <기록 번호: 3,5-9,...> <따로 받은 나가기 기록 번호(carry)>
  = owner limit cap order by vices muted all dead frozen closed chain okv            바로 앞 case에서 나와야 하는 상태
종류마다 값: genesis <부방장 수> <정원> [<명단> <부방장> <막힌 사람> <전체 막기> <예전 방>], add/kick/promote/demote <사람>,
  mute <사람> <T|F>, all <T|F>, limit <수>, close <다음 방>, dissolve/pin/leave 없음
상태: order는 명단(들어온 순서), by는 명단의 사람마다 들인 기록의 번호, chain은 인정된 방장 줄, okv는 인정된 부방장 기록(번호순)
"""
import random,sys
import check
from rules import *

def tok(x):
    if x is True: return 'T'
    if x is False: return 'F'
    if isinstance(x,(tuple,list,set,frozenset)): return ','.join(x) or '-'
    return str(x)

class Room:
    def __init__(s,name): s.name=name; s.recs=[]; s.idx={}; s.cases=[]; s.seen=set()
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

def rnd_cap(seed): return (9,9,9,5,20)[seed%5]

if __name__=='__main__':
    out=[]
    for l in __doc__.strip().split('\n'): out.append(('# '+l).rstrip())
    old=sys.stdout; sys.stdout=sys.stderr
    rooms=[scenarios()]+[fuzzed(seed) for seed in range(50)]
    sys.stdout=old
    for r in rooms: r.dump(out)
    print('\n'.join(out))
    print(f'rooms {len(rooms)} records {sum(len(r.recs) for r in rooms)} cases {sum(len(r.cases) for r in rooms)}',file=sys.stderr)
