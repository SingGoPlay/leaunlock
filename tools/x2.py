import array
LIB='/workspace/leaudio/reverse/libbluetooth_jni.so'
d=open(LIB,'rb').read(); TOFF=0x3a8000
w=array.array('I'); w.frombytes(d[TOFF:TOFF+0xc875b8])
def sext(v,b):
    v&=(1<<b)-1
    return v-(1<<b) if v&(1<<(b-1)) else v
def s4(s):
    p=b'\x00'+s.encode()+b'\x00'
    return d.find(p)+1
names=['persist.bluetooth.leaudio.allow_list','persist.bluetooth.leaudio.bypass_allow_list',
       'persist.sys.oplus.bt.le_audio_white_list_enable','persist.sys.bt.lea.forcediscover']
tg={n:s4(n) for n in names}
for n,a in tg.items(): print(f'{n:52s} 0x{a:x}' if a>1 else f'{n:52s} (未找到)')
res={n:[] for n in names}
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
            for n,a in tg.items():
                if a>1 and v==a: res[n].append(TOFF+i*4)
        pend.pop(rd,None)
print()
for n,l in res.items(): print(f'{n:52s}', [hex(x) for x in l[:6]])
