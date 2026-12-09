import array, sys
LIB='/workspace/leaudio/reverse/libbluetooth_jni.so'
d=open(LIB,'rb').read()
TOFF=0x3a8000; TSIZE=0xc875b8
w=array.array('I'); w.frombytes(d[TOFF:TOFF+TSIZE])
def sext(v,b):
    v&=(1<<b)-1
    return v-(1<<b) if v&(1<<(b-1)) else v
targets={
 'in_whitelist_1m':0x65daa,
 'not_in_whitelist':0xad88a,
 'in_whitelist_brace':0xbee7f,
}
res={k:[] for k in targets}
pend={}
for i in range(len(w)):
    x=w[i]
    if (x&0x9F000000)==0x90000000:
        rd=x&0x1f; imm=((x>>5)&0x7FFFF)<<2|((x>>29)&3)
        pend[rd]=((TOFF+i*4)&~0xFFF)+sext(imm,21)*4096
    elif (x&0x7F000000)==0x11000000:
        rd=x&0x1f; rn=(x>>5)&0x1f
        if rn in pend and not (x>>22)&1:
            v=pend[rn]+((x>>10)&0xFFF)
            for k,a in targets.items():
                if v==a: res[k].append(TOFF+i*4)
        pend.pop(rd,None)
def fnstart(a,span=4000):
    i=(a-TOFF)//4
    for j in range(i,max(i-span,0),-1):
        if w[j]==0xd503233f: return TOFF+j*4
for k,l in res.items():
    print(f'{k:22s}', [hex(x) for x in l[:6]], '-> fns', [hex(fnstart(x)) for x in l[:6]])
