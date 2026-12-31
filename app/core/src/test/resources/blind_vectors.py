#!/usr/bin/env python3
"""눈가림한 ECDH(잠금 version 3)의 시험 벡터를 만든다. 앱의 코틀린 구현과 따로 짠 것이다.

표준 라이브러리만 쓰고 점 연산을 직접 한다. 시험 벡터를 만드는 데만 쓰고 앱에는 들어가지 않는다.
쓰는 법: python3 blind_vectors.py > blind-vectors.txt
"""
import hashlib

P = 0xffffffff00000001000000000000000000000000ffffffffffffffffffffffff
N = 0xffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551
B = 0x5ac635d8aa3a93e7b3ebbd55769886bc651d06b0cc53b0f63bce3c3e27d2604b
LABEL = b"mailbox-blind-point-v1"


def lift(x):
    """x가 곡선 위에 있으면 짝수인 y를, 아니면 None을 준다."""
    if x >= P:
        return None
    rhs = (x * x * x - 3 * x + B) % P
    y = pow(rhs, (P + 1) // 4, P)
    if y * y % P != rhs or y == 0:
        return None
    return y if y % 2 == 0 else P - y


def to_point(a):
    counter = 0
    while True:
        x = int.from_bytes(hashlib.sha256(LABEL + a + counter.to_bytes(4, "big")).digest(), "big")
        y = lift(x)
        if y is not None:
            return counter, x, y
        counter += 1


def add(p, q):
    if p is None:
        return q
    if q is None:
        return p
    (x1, y1), (x2, y2) = p, q
    if x1 == x2 and (y1 + y2) % P == 0:
        return None
    if p == q:
        s = (3 * x1 * x1 - 3) * pow(2 * y1, -1, P) % P
    else:
        s = (y2 - y1) * pow(x2 - x1, -1, P) % P
    x3 = (s * s - x1 - x2) % P
    return x3, (s * (x1 - x3) - y1) % P


def mul(k, p):
    out = None
    while k:
        if k & 1:
            out = add(out, p)
        p = add(p, p)
        k >>= 1
    return out


def h(n):
    return n.to_bytes(32, "big").hex()


def find(want):
    i = 0
    while True:
        a = hashlib.sha256(b"vector %d" % i).digest()
        counter, x, y = to_point(a)
        if want(counter, x):
            return a
        i += 1


def main():
    inputs = [bytes(32), bytes([0xff] * 32), hashlib.sha256(b"vector").digest()]
    # x의 앞 바이트가 0인 것, 앞 두 바이트가 0인 것, 번호가 3 이상인 것, 6 이상인 것.
    inputs.append(find(lambda c, x: x >> 248 == 0))
    inputs.append(find(lambda c, x: x >> 240 == 0))
    inputs.append(find(lambda c, x: c >= 3))
    inputs.append(find(lambda c, x: c >= 6))
    print("# a counter x y k x(k*P)")
    for i, a in enumerate(inputs):
        counter, x, y = to_point(a)
        k = int.from_bytes(hashlib.sha256(b"key %d" % i).digest(), "big") % (N - 1) + 1
        kx, _ = mul(k, (x, y))
        print(a.hex(), counter, h(x), h(y), h(k), h(kx))
    # x(k*P)의 앞 바이트가 0인 것. 길이가 줄어드는 구현을 잡는다.
    a = hashlib.sha256(b"short").digest()
    counter, x, y = to_point(a)
    i = 0
    while True:
        k = int.from_bytes(hashlib.sha256(b"short key %d" % i).digest(), "big") % (N - 1) + 1
        kx, _ = mul(k, (x, y))
        if kx >> 248 == 0:
            break
        i += 1
    print(a.hex(), counter, h(x), h(y), h(k), h(kx))


main()
