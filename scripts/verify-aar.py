#!/usr/bin/env python3
"""Verify exact AAR JNI coverage, architecture, alignment and bytes; no private content."""
import pathlib, struct, sys, zipfile, hashlib
ABIS={"arm64-v8a":(2,183),"armeabi-v7a":(1,40),"x86":(1,3),"x86_64":(2,62)}
def verify_elf(data,abi):
    cls,machine=ABIS[abi]
    assert data[:4]==b"\x7fELF" and data[4]==cls and data[5]==1, f"{abi}: ELF class/endianness"
    assert struct.unpack_from("<H",data,18)[0]==machine, f"{abi}: ELF machine"
    if cls==1:
        off=struct.unpack_from("<I",data,28)[0]
        entsize,num=struct.unpack_from("<HH",data,42)
    else:
        off=struct.unpack_from("<Q",data,32)[0]
        entsize,num=struct.unpack_from("<HH",data,54)
    assert entsize >= (32 if cls==1 else 56) and off+entsize*num<=len(data), f"{abi}: program header bounds"
    loads=0
    for i in range(num):
        p=off+i*entsize
        if struct.unpack_from("<I",data,p)[0]!=1: continue
        loads+=1
        if cls==1:
            p_offset,p_vaddr=struct.unpack_from("<II",data,p+4)
            align=struct.unpack_from("<I",data,p+28)[0]
        else:
            p_offset,p_vaddr=struct.unpack_from("<QQ",data,p+8)
            align=struct.unpack_from("<Q",data,p+48)[0]
        assert align==16384 and p_offset%align==p_vaddr%align, f"{abi}: PT_LOAD not 16KiB aligned"
    assert loads>0, f"{abi}: no PT_LOAD"
    return loads

def verify(path,generated,apk=False):
    nameprefix="lib" if apk else "jni"
    with zipfile.ZipFile(path) as z:
        paths=[i for i in z.namelist() if i.endswith("/libadb_frame_scan.so")]
        assert sorted(paths)==sorted(f"{nameprefix}/{abi}/libadb_frame_scan.so" for abi in ABIS), f"{path}: missing/duplicate ABI"
        for abi in ABIS:
            data=z.read(f"{nameprefix}/{abi}/libadb_frame_scan.so")
            expected=(generated/abi/"libadb_frame_scan.so").read_bytes()
            assert data==expected, f"{abi}: library differs from verified build"
            loads=verify_elf(data,abi)
            print(f"{path.name} {abi} {len(data)} bytes {loads} PT_LOAD align=16384 sha256={hashlib.sha256(data).hexdigest()}")
    print(f"{path} sha256={hashlib.sha256(path.read_bytes()).hexdigest()}")
if __name__=="__main__":
    aar=pathlib.Path(sys.argv[1]); generated=pathlib.Path(sys.argv[2]); verify(aar,generated)
    if len(sys.argv)>3: verify(pathlib.Path(sys.argv[3]),generated,apk=True)
